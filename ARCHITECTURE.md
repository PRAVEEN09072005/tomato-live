# Tomato Live — Architecture

This document describes how Tomato Live is put together, which invariants the database enforces, how the asynchronous dispatch and payment flows behave under concurrency, and where the design trades one property for another.

---

## 1. System context

```mermaid
flowchart LR
    subgraph Clients
        C[Customer app / API client]
        R[Restaurant app / API client]
        D[Rider app / API client<br/>GPS ping every ~5s]
        P[Payment provider]
        E[Evaluator / load simulator]
    end

    subgraph App["Tomato Live (Spring Boot 3.5, Java 21)"]
        SEC[Security filter chain<br/>stateless JWT HS256 · RBAC · error envelope]
        API[Order / Rider / Payment / Support / Tracking / Eval controllers]
        SVC[Domain services<br/>OrderService · OfferService · DispatchService ·<br/>RiderLocationService · PaymentWebhookService ·<br/>TrackingService · SupportService]
        BG[Background schedulers<br/>drainQueue · expireOverdueOffers ·<br/>requeueStrandedOrders · SSE heartbeat]
        SSE[SSE emitter registry<br/>orderId → CopyOnWriteArraySet of emitters]
    end

    subgraph PG["PostgreSQL — source of truth"]
        DB[(users · profiles · orders · order_events ·<br/>dispatch_offers · payment_events)]
    end

    subgraph RD["Redis — ephemeral"]
        GEO[(riders:geo<br/>GEO SET + TTL rider:online:id)]
        Q[(dispatch:queue LIST<br/>dispatch:queued SET)]
    end

    C & R & D -->|HTTPS + JWT| SEC --> API --> SVC
    P -->|POST /api/payments/webhook<br/>HMAC-SHA256| API
    E -->|POST /api/eval/actors<br/>when enabled| API
    C <-->|SSE /api/orders/:id/track| SSE
    SVC --> DB
    SVC --> GEO
    SVC --> Q
    BG --> Q
    BG --> DB
    BG --> GEO
    SVC --> SSE
    BG --> SSE
```

The application is a single Spring Boot deployable. It is **stateless at the HTTP layer** (no sessions, JWT only); PostgreSQL holds all durable state and Redis holds only ephemeral presence, geospatial indexes and the dispatch queue. Every Redis structure can be rebuilt from PostgreSQL (or degrades gracefully), while PostgreSQL cannot be lost.

### Module map

| Package | Responsibility |
|---|---|
| `auth` | Registration/login, BCrypt, JWT issuing/parsing, `DataSeeder`, JWT filter |
| `config` | Spring Security rules, OpenAPI (`/docs`), typed `TomatoProperties` |
| `common` | `ApiException`, `ErrorCode`, `ErrorEnvelope`, `GlobalExceptionHandler`, `Haversine`, `AfterCommit`, `DbTime`, `SecurityUtils` |
| `orders` | `OrderService` (idempotency, state machine, capacity release, post-commit events), `OrderRepository`, request/response records |
| `rider` | `RiderLocationService` (presence + GEO), `RiderController` (ping, inbox, accept, reject) |
| `dispatch` | `DispatchQueue` (Redis Lua), `DispatchWorker` (schedulers), `DispatchService` (choose rider + create offer), `OfferService` (transactional accept/reject/inbox) |
| `tracking` | `TrackingService` (in-process SSE fan-out + heartbeat), `EtaCalculator` (Haversine), `TrackingController` |
| `payment` | `PaymentWebhookService` (skew, HMAC, dedupe, apply), `PaymentController` (raw `byte[]`) |
| `support` | `SupportService` (deterministic threshold rules), `OrderLookupTool`, `RiderAvailabilityTool`, `DelayReason` |
| `eval` | `EvalActorController` (feature-gated actor provisioning) |

---

## 2. Data model

```mermaid
erDiagram
    USERS ||--o| CUSTOMER_PROFILES : "has"
    USERS ||--o| RESTAURANT_PROFILES : "has"
    USERS ||--o| RIDERS : "has"
    CUSTOMER_PROFILES ||--o{ ORDERS : "places"
    RESTAURANT_PROFILES ||--o{ ORDERS : "receives"
    RIDERS ||--o{ ORDERS : "delivers (rider_id)"
    ORDERS ||--o{ ORDER_EVENTS : "audit trail"
    ORDERS ||--o{ DISPATCH_OFFERS : "offered via"
    RIDERS ||--o{ DISPATCH_OFFERS : "receives"
    ORDERS ||--o{ PAYMENT_EVENTS : "settled by"

    USERS {
        uuid id PK
        varchar email "unique on lower(email)"
        varchar password_hash
        varchar full_name
        user_role role "CUSTOMER|RESTAURANT|RIDER|ADMIN"
        boolean enabled
    }
    RIDERS {
        uuid user_id PK,FK
        int capacity "1..100"
        int active_orders "0..capacity CHECK"
        varchar vehicle_type
        double current_lat
        double current_lng
        timestamptz last_location_at
        boolean is_active
    }
    ORDERS {
        uuid id PK
        uuid customer_id FK
        uuid restaurant_id FK
        uuid rider_id FK "nullable until offer accepted"
        order_status status "PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED"
        payment_status payment_status "PENDING|SUCCEEDED|FAILED"
        varchar idempotency_key "UNIQUE(customer_id, idempotency_key)"
        numeric subtotal
        numeric delivery_fee
        numeric total "CHECK(total = subtotal + delivery_fee)"
        varchar currency
        jsonb items
        double delivery_lat
        double delivery_lng
        timestamptz accepted_at, ready_at, picked_up_at, delivered_at, cancelled_at
    }
    DISPATCH_OFFERS {
        uuid id PK
        uuid order_id FK
        uuid rider_id FK
        offer_status status "PENDING|ACCEPTED|REJECTED|EXPIRED|CANCELLED"
        timestamptz expires_at
        timestamptz responded_at
        timestamptz created_at "UNIQUE(order_id, rider_id)"
    }
    ORDER_EVENTS {
        bigserial id PK
        uuid order_id FK
        varchar event_type
        order_status from_status
        order_status to_status
        uuid actor_id
        user_role actor_role
        jsonb details
        timestamptz created_at
    }
    PAYMENT_EVENTS {
        varchar event_id PK "provider event id — dedupe key"
        uuid order_id FK "nullable for unrelated events"
        varchar event_type
        jsonb payload
        bigint signature_timestamp
        varchar processing_result "PROCESSED|IGNORED|RECEIVED"
        timestamptz processed_at
    }
```

### Redis keys

| Key | Type | Written by | Meaning |
|---|---|---|---|
| `riders:geo` | GEO (sorted set) | `POST /api/riders/{id}/location` (`GEOADD`) | Latest `(lng, lat)` per rider id. Historical members whose TTL expired are filtered out at read time. |
| `rider:online:<riderId>` | STRING + TTL (`RIDER_ONLINE_TTL_SECONDS` = 60) | Location ping (`SET … EX 60`) | Live presence. Absence means offline. |
| `dispatch:queue` | LIST | `READY` after-commit hook, reject/expiry redispatch (`LPUSH`), worker (`RPOP`) | FIFO of order ids awaiting a dispatch attempt. |
| `dispatch:queued` | SET | Enqueue script (`SADD`), pop script (`SREM`) | Coalesces duplicate enqueue requests while an order is waiting. |

### Database-enforced invariants (defence in depth)

| Invariant | Mechanism |
|---|---|
| One order per `(customer_id, idempotency_key)` under any concurrency | `CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key)` + `INSERT … ON CONFLICT DO NOTHING` |
| At most one `PENDING` offer per order | Partial unique index `uq_dispatch_offers_one_pending_per_order ON dispatch_offers(order_id) WHERE status = 'PENDING'` |
| A rider is offered a given order at most once | `CONSTRAINT uq_dispatch_offers_order_rider UNIQUE (order_id, rider_id)` |
| Rider capacity can never overflow or go negative | `CHECK (active_orders >= 0 AND active_orders <= capacity)` + conditional `UPDATE … WHERE active_orders < capacity` + `GREATEST(active_orders - 1, 0)` on release |
| Order total is always consistent | `CHECK (total = subtotal + delivery_fee)` |
| Order status forms a strict DAG | PostgreSQL ENUM `order_status`; transitions validated in `OrderStatus.canTransitionTo` inside a row-locked transaction and written by a conditional `UPDATE … WHERE id = ? AND status = ?` |
| Payment event processed at most once | `payment_events.event_id PRIMARY KEY` + `INSERT … ON CONFLICT (event_id) DO NOTHING` in the same transaction as the order update |
| Fast recovery queries stay fast as tables grow | Partial indexes on active rider workload, `READY` unassigned orders, open restaurant orders, unpaid `PLACED` orders, pending offer expiry, pending offers per rider |

---

## 3. Order state machine

```mermaid
stateDiagram-v2
    [*] --> PLACED: POST /api/orders<br/>(Idempotency-Key, ON CONFLICT DO NOTHING)
    PLACED --> ACCEPTED: restaurant / admin<br/>requires payment_status = SUCCEEDED
    ACCEPTED --> READY: restaurant / admin<br/>afterCommit: enqueue dispatch job
    READY --> PICKED_UP: assigned rider / admin<br/>(offer was accepted)
    PICKED_UP --> DELIVERED: assigned rider / admin<br/>release rider capacity
    PLACED --> CANCELLED: customer / restaurant / admin
    ACCEPTED --> CANCELLED: customer / restaurant / admin
    READY --> CANCELLED: customer / restaurant / admin<br/>cancel pending offers · release capacity if assigned
    DELIVERED --> [*]
    CANCELLED --> [*]
```

- Any other edge (skipping a state, moving backwards, re-cancelling, cancelling after `PICKED_UP`, leaving a terminal state) returns **409 `ILLEGAL_TRANSITION`**.
- Authorization is checked before legality: a role that may never trigger a transition receives **403 `FORBIDDEN`**.
- `PLACED → ACCEPTED` is additionally gated on `payment_status = 'SUCCEEDED'`; otherwise **409 `PAYMENT_NOT_VERIFIED`**.
- Every transition is executed under `SELECT … FROM orders WHERE id = ? FOR UPDATE`, followed by a conditional `UPDATE`, followed by an `order_events` row in the same transaction.
- `AfterCommit` callbacks (SSE broadcast, dispatch enqueue) run only once the transaction commits, so no worker or subscriber can observe uncommitted state. If a post-commit side effect fails it is logged and does not turn a committed transition into an HTTP 500; the retry scanner recovers dispatch.

---

## 4. Asynchronous dispatch (M4)

### 4.1 Enqueue → offer → accept

```mermaid
sequenceDiagram
    autonumber
    participant Rest as Restaurant
    participant API as OrderController / OrderService
    participant PG as PostgreSQL
    participant Q as Redis queue (Lua)
    participant W as DispatchWorker (scheduled)
    participant Geo as Redis GEO + presence
    participant Rider as Rider
    participant SSE as TrackingService

    Rest->>API: POST /api/orders/{id}/status {"status":"READY"}
    API->>PG: BEGIN · SELECT order FOR UPDATE
    API->>PG: UPDATE orders SET status='READY', ready_at=now() WHERE status='ACCEPTED'
    API->>PG: INSERT order_events ORDER_READY · COMMIT
    Note over API: HTTP response returns here (no dispatch in request thread)
    API-->>SSE: afterCommit: publish order_status
    API-->>Q: afterCommit: ENQUEUE_SCRIPT (SADD dispatch:queued; if new LPUSH dispatch:queue)

    loop every DISPATCH_POLL_INTERVAL_MS (150 ms)
        W->>Q: POP_SCRIPT (RPOP dispatch:queue; SREM dispatch:queued)
        W->>PG: BEGIN · SELECT order FOR UPDATE
        alt order not READY or already assigned
            W->>PG: COMMIT (skip)
        else dispatchable
            W->>PG: lock pending offer (if any) · expire it if past expires_at
            W->>Geo: GEOSEARCH riders:geo FROMLONLAT pickup BYRADIUS 5km ASC LIMIT 100<br/>(fallback GEORADIUS on Redis < 6.2)
            Geo-->>W: rider ids by distance
            W->>Geo: MGET rider:online:<id> … (drop expired TTL keys)
            W->>PG: for each candidate nearest-first:<br/>skip if already offered · skip if active_orders ≥ capacity or inactive
            W->>PG: INSERT dispatch_offers (PENDING, expires_at = now() + 30s)<br/>ON CONFLICT DO NOTHING
            W->>PG: INSERT order_events OFFER_CREATED · COMMIT
        end
    end

    loop every ~0.5 s
        Rider->>API: GET /api/riders/{me}/offers (JWT)
        API->>PG: SELECT PENDING offers, expires_at > now(), order READY & rider_id IS NULL
        API-->>Rider: {"offers":[{"offer_id":"…","order_id":"…"}]}
    end

    Rider->>API: POST /api/riders/{me}/offers/{offerId}/accept
    API->>PG: BEGIN
    API->>PG: SELECT order_id FROM dispatch_offers (no lock)
    API->>PG: SELECT order FOR UPDATE
    API->>PG: SELECT offer FOR UPDATE
    API->>PG: SELECT rider FOR UPDATE
    alt expired (expires_at <= now())
        API->>PG: UPDATE offer SET status='EXPIRED' WHERE status='PENDING'<br/>INSERT event OFFER_EXPIRED · COMMIT
        API-->>Rider: 409 OFFER_EXPIRED
        API-->>Q: afterCommit: enqueue order for next rider
    else rider at capacity
        API->>PG: UPDATE offer SET status='REJECTED' WHERE status='PENDING'<br/>INSERT event OFFER_REJECTED · COMMIT
        API-->>Rider: 409 RIDER_CAPACITY_FULL
        API-->>Q: afterCommit: enqueue order for next rider
    else eligible
        API->>PG: UPDATE orders SET rider_id=? WHERE id=? AND rider_id IS NULL AND status='READY'
        API->>PG: UPDATE riders SET active_orders=active_orders+1 WHERE active_orders < capacity AND is_active
        API->>PG: UPDATE dispatch_offers SET status='ACCEPTED' WHERE id=? AND status='PENDING' AND expires_at > now()
        API->>PG: INSERT event OFFER_ACCEPTED · COMMIT
        API-->>Rider: 200 {offer: ACCEPTED, order: READY, order.rider_id: me, active_orders, capacity}
        API-->>SSE: afterCommit: publish order_status (READY + rider_id)
    end
```

### 4.2 Offer expiry, rejection and recovery

```mermaid
sequenceDiagram
    autonumber
    participant Sweep as expireOverdueOffers (200 ms)
    participant Scan as requeueStrandedOrders (1 s)
    participant Q as Redis queue
    participant W as DispatchWorker
    participant PG as PostgreSQL

    Sweep->>PG: UPDATE dispatch_offers SET status='EXPIRED', responded_at=now()<br/>WHERE status='PENDING' AND expires_at <= now() RETURNING id, order_id, rider_id
    Sweep->>PG: INSERT order_events OFFER_EXPIRED (reason=offer_timeout) per row
    Sweep->>Q: ENQUEUE each affected order_id

    Note over Q,W: Rider POST …/reject behaves like expiry:<br/>REJECTED → event OFFER_REJECTED → afterCommit enqueue

    W->>Q: pop order_id
    W->>PG: lock order · lock/expire overdue pending offer<br/>select candidates, skipping riders already in dispatch_offers(order_id)
    W->>PG: create PENDING offer for the next nearest eligible rider<br/>(or NO_ELIGIBLE_RIDER if none)

    loop every DISPATCH_RETRY_SCAN_INTERVAL_MS (1 s)
        Scan->>PG: SELECT READY, rider_id IS NULL, ready_at within retry window,<br/>NOT EXISTS active PENDING offer ORDER BY ready_at LIMIT 200
        Scan->>Q: ENQUEUE (deduped by dispatch:queued SET)
    end
```

Why three loops? Each covers a different failure:

| Failure mode | Recovered by |
|---|---|
| Rider ignores or rejects an offer / 30 s passes | `expireOverdueOffers` + reject path re-enqueue |
| No rider online when the order became `READY` | `requeueStrandedOrders` keeps retrying (deduped) while the order is within `DISPATCH_RETRY_WINDOW_MINUTES` |
| App crashes after `READY` commit or between queue pop and offer insert | `requeueStrandedOrders` sees a `READY` order with no pending offer and re-enqueues it |
| Redis unavailable | `DispatchQueue` falls back to a JVM-local queue; the re-enqueue path also works through the DB scanner |

### 4.3 Concurrency arguments

**Accept race on the same offer (N concurrent accepts).** Every accept locks the same `orders` row first, so they serialise. The first transaction sees `PENDING`, valid `expires_at`, and capacity, applies the three conditional updates and commits `ACCEPTED`. Every later transaction acquires the lock after that commit, re-reads the offer as `ACCEPTED` under `READ COMMITTED`, and returns 409 `OFFER_ALREADY_HANDLED`. Exactly one 200 is possible.

**Two different offers accepted by the same rider at capacity.** Accepts for different orders lock different `orders` rows concurrently, then lock their own `dispatch_offers` rows, then contend on the same `riders` row (`FOR UPDATE`). They serialise at the rider lock: the first increments `active_orders` to `capacity`; the second re-reads `active_orders >= capacity` and takes the capacity branch — committing `REJECTED` + `OFFER_REJECTED` and returning 409 `RIDER_CAPACITY_FULL`, then re-enqueuing the order after commit. The `CHECK (active_orders <= capacity)` and `WHERE active_orders < capacity` guard make overflow impossible even if the in-memory check were bypassed.

**Deadlock freedom.** All transactions that touch more than one of `{orders, dispatch_offers, riders}` acquire locks in the order **orders → dispatch_offers → riders**:

- `DispatchService.dispatchOrder`: order → pending offer.
- `OfferService.acceptInTransaction`: order → offer → rider.
- `OfferService.rejectInTransaction`: order → offer.
- `OrderService.changeStatus`: order (implicitly touches offers/riders by id via `UPDATE`, no shared row locks out of order).
- `PaymentWebhookService`: order only.

**No double assignment.** Assignment happens only in the accept transaction. The order update carries `WHERE rider_id IS NULL AND status = 'READY'`, the offer update carries `WHERE status = 'PENDING' AND expires_at > now()`, and if any conditional update returns 0 the transaction is marked rollback-only and a 409 is returned. Combined with the order row lock, two offers for the same order can never both win (and the partial unique index means two pending offers cannot exist in the first place).

**Failed accepts persist their terminal offer status.** `OfferService` uses `TransactionTemplate` instead of `@Transactional`. When a rider accepts after the 30 s window (or at capacity), the transaction marks the offer `EXPIRED`/`REJECTED`, writes the audit event, registers a post-commit re-enqueue, and **commits**. Only after `execute(...)` returns does the method throw the stored `ApiException` (409). A plain `@Transactional` method that both mutates and throws would roll the `EXPIRED`/`REJECTED` marker back.

**Late accept boundary.** The deadline is evaluated against the database clock (`SELECT now()`), and the final conditional update repeats `expires_at > ?` with that same timestamp. The expiry sweeper (`expires_at <= now()`) and the accept path (`expires_at <= now()`) agree on the boundary; whichever runs first flips the offer from `PENDING` and the other observes the terminal status. Server clock skew between nodes is therefore irrelevant.

**Capacity release exactly once.** Capacity is consumed exactly once per accepted offer and released only in `OrderService.changeStatus` when the locked order moves to `DELIVERED` or `CANCELLED` and has a non-null `rider_id`, using `GREATEST(active_orders - 1, 0)`. Because terminal states cannot be re-entered and every transition holds the order row lock, double release is not reachable.

---

## 5. Payment webhook (M6)

```mermaid
sequenceDiagram
    autonumber
    participant PP as Payment provider
    participant PC as PaymentController
    participant PS as PaymentWebhookService
    participant PG as PostgreSQL
    participant SSE as TrackingService

    PP->>PC: POST /api/payments/webhook<br/>X-Signature: t=1710000000,v1=<hex><br/>raw bytes body
    PC->>PS: handle(header, raw byte[])
    PS->>PS: parse t and v1 candidates (malformed/missing → 401 INVALID_SIGNATURE)
    PS->>PS: |now - t| > tolerance (300 s)? → 401 STALE_WEBHOOK
    PS->>PS: HMAC-SHA256(secret, ascii("t.") + rawBody)<br/>compare each candidate with MessageDigest.isEqual
    alt mismatch
        PS-->>PC: 401 INVALID_SIGNATURE (no DB access)
    else verified
        PS->>PS: parse JSON (400 INVALID_WEBHOOK_PAYLOAD on bad JSON / missing event_id or type)
        alt type == payment.succeeded
            PS->>PG: BEGIN · SELECT order FOR UPDATE (404 if unknown)
        end
        PS->>PG: INSERT INTO payment_events … processing_result='RECEIVED'<br/>ON CONFLICT (event_id) DO NOTHING
        alt inserted == 0 (duplicate / concurrent duplicate)
            PS-->>PC: 200 {duplicate:true, result:"DUPLICATE"} (no side effects)
        else inserted == 1, other event type
            PS->>PG: UPDATE payment_events processing_result='IGNORED' · COMMIT
            PS-->>PC: 200 {duplicate:false, result:"IGNORED"}
        else inserted == 1, payment.succeeded
            PS->>PG: UPDATE orders SET payment_status='SUCCEEDED', payment_reference, updated_at<br/>INSERT order_events PAYMENT_SUCCEEDED<br/>UPDATE payment_events processing_result='PROCESSED' · COMMIT
            PS-->>SSE: afterCommit: publish order_status
            PS-->>PC: 200 {duplicate:false, result:"PROCESSED", payment_status:"SUCCEEDED"}
        end
    end
```

Security properties:

- **Raw-body signing.** The controller accepts `byte[]` and HMAC is computed over exactly those bytes, so JSON whitespace/key-order changes by any intermediary break verification as intended. Verification happens before JSON parsing.
- **Replay window.** Timestamps outside ±`PAYMENT_WEBHOOK_TOLERANCE_SECONDS` (default 300 s) are rejected with `STALE_WEBHOOK`, limiting replay of captured requests.
- **Constant-time comparison.** `MessageDigest.isEqual` is used for each parsed 32-byte candidate; all candidates are evaluated so timing does not reveal which matched.
- **Exactly-once effect.** `payment_events.event_id` is the primary key. The insert and the order update share one transaction; a concurrent duplicate blocks on the primary-key conflict until the first commits, then receives `0` rows and returns `DUPLICATE`. The order row is locked `FOR UPDATE`, so a payment confirmation and a status transition serialise on the same row (`PLACED → ACCEPTED` always sees the committed `SUCCEEDED` flag).
- **Separate gate.** Even if a webhook is authentic, only `type == "payment.succeeded"` sets `payment_status`. The order state machine independently checks the flag, so neither component trusts the other's validation.

---

## 6. Live tracking over SSE (M5)

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer (EventSource / HTTP client)
    participant TC as TrackingController
    participant TS as TrackingService
    participant PG as PostgreSQL
    participant Rider as Rider

    C->>TC: GET /api/orders/{id}/track (Authorization: Bearer … or ?token=…)
    TC->>PG: OrderService.get(id, actor) — RBAC + existence (401/403/404 before streaming)
    TC->>TS: subscribe(orderId)
    TS->>PG: load order + assigned rider's latest coordinates
    TS->>C: data: {"type":"snapshot", order, eta, …}
    Note over TS,C: emitter timeout 0 · heartbeat "ping" every 15 s · reconnect ~3 s

    Note over Rider: POST /api/riders/{id}/location (GPS ping every ~5 s)
    Rider->>PG: update riders.current_lat/lng, last_location_at
    Rider->>TS: publishRiderLocation(riderId, lat, lng, now)
    TS->>PG: SELECT active READY/PICKED_UP orders assigned to rider
    loop each subscriber of each active order
        TS->>TS: Haversine(lat,lng → delivery_lat,lng) / RIDER_SPEED_KMH
        TS->>C: data: {"type":"rider_location", lat, lng, distance_km, eta_seconds, eta_minutes, eta}
    end

    Note over PG,C: Restaurant READY / rider accept / PICKED_UP / DELIVERED / payment
    PG-->>TS: afterCommit publishOrderUpdate(orderId)
    TS->>C: data: {"type":"order_status", status, payment_status, rider_id, order, eta}
```

- Frames are **unnamed** SSE events (`data: <json>`), so a browser can use `EventSource.onmessage` and switch on the JSON `type` (`snapshot`, `order_status`, `rider_location`, `ping`).
- The stream uses one `SseEmitter` per subscriber with no timeout; completion/timeout/error callbacks unregister the emitter, and a failed `send` cleans up the dead emitter.
- ETA is never stored: it is recalculated from the rider's latest coordinates on each ping and when building snapshots/status frames. If there is no rider location the `eta.available` flag is `false` and numeric ETA fields are `null`/absent; for `DELIVERED` the ETA is zero with `source: "delivered"`.
- **Multi-instance limitation.** The emitter registry is in-process. Running multiple app instances behind a load balancer would require either sticky sessions per order (all tracking clients of an order pinned to one node) or a shared fan-out layer (Redis Pub/Sub or Streams: publish `order:{id}` events from any node; every node forwards to its local emitters). The registry is isolated in `TrackingService` so that swap does not affect the rest of the domain.

---

## 7. Grounded support (M7)

```mermaid
flowchart LR
    Q[POST /api/support/ask<br/>question + optional order_id] --> R[resolve order UUID<br/>missing → 400 ORDER_ID_REQUIRED]
    R --> A[OrderService.get<br/>RBAC + existence]
    A --> T1[OrderLookupTool<br/>order · restaurant · timing columns · offer counts]
    A --> T2[RiderAvailabilityTool<br/>Redis GEOSEARCH + presence MGET<br/>assigned rider location]
    A --> T3[EtaCalculator<br/>Haversine rider→dropoff ETA]
    T1 & T2 & T3 --> F[facts map]
    F --> RULES{threshold rules<br/>by order status}
    RULES --> DR[delay_reason<br/>NONE · PAYMENT_PENDING · KITCHEN_PREP_DELAY ·<br/>NO_RIDER_AVAILABLE · DISPATCH_TIMEOUT · TRAFFIC_OR_TRANSIT_DELAY]
    RULES --> ETA[eta_seconds · eta_minutes · delay_minutes]
    DR & ETA --> ANS[answer rendered only from facts]
    F & ANS --> OUT[SupportResponse]
```

Rule priority by status:

| Status | First matching condition → `delay_reason` |
|---|---|
| `DELIVERED` / `CANCELLED` | `NONE` (ETA 0) |
| `PLACED` | `payment_status != SUCCEEDED` → `PAYMENT_PENDING`; else age > 300 s → `KITCHEN_PREP_DELAY`; else `NONE` |
| `ACCEPTED` | time since acceptance > 300 s → `KITCHEN_PREP_DELAY`; else `NONE` |
| `READY`, unassigned | active pending offer and previously expired offer (or pending beyond 45 s) → `DISPATCH_TIMEOUT`; any expired offer → `DISPATCH_TIMEOUT`; no eligible online rider within radius → `NO_RIDER_AVAILABLE`; ready age > 45 s → `DISPATCH_TIMEOUT`; else `NONE` |
| `READY`, assigned | `NONE` (ETA from live rider ping + handover allowance or baseline) |
| `PICKED_UP` | elapsed since pickup > baseline transit + 60 s grace, or live rider ETA > expected remaining + grace → `TRAFFIC_OR_TRANSIT_DELAY`; else `NONE` |

The support "AI" is deliberately a deterministic tool-using planner. There is no model call, so answers are reproducible, auditable and impossible to hallucinate beyond the returned facts. Thresholds are configuration (`SUPPORT_*`, `RIDER_SPEED_KMH`), not hard-coded.

---

## 8. Timeouts, recovery and failure modes

| Mechanism | Setting | Behaviour on trigger | Recovery |
|---|---|---|---|
| Offer response window | `DISPATCH_OFFER_TIMEOUT_SECONDS=30` | Accept/reject after `expires_at` → 409 `OFFER_EXPIRED`; offer marked `EXPIRED` and committed; order re-enqueued after commit | Next nearest rider offered by worker; retry scanner as backstop |
| Expiry sweeper | `DISPATCH_EXPIRY_INTERVAL_MS=200` | `UPDATE … WHERE status='PENDING' AND expires_at <= now() RETURNING` then event + enqueue | Re-offer to next rider |
| Queue poll | `DISPATCH_POLL_INTERVAL_MS=150` | Bounded to 500 jobs per tick; each job own transaction | Failures logged, scanner re-enqueues |
| Stranded-order scanner | `DISPATCH_RETRY_SCAN_INTERVAL_MS=1000`, window 30 min | Re-enqueues `READY` unassigned orders with no pending offer (deduped) | Covers "no rider online" and crashes |
| Rider offline | `RIDER_ONLINE_TTL_SECONDS=60` (~12 missed 5 s pings) | Presence key expires; `MGET` filters rider out of candidates; an assigned rider going offline keeps the assignment (ETA becomes unknown/unavailable) and support reports `assigned_rider_online: false` | Rider reappears with next ping |
| Payment skew | `PAYMENT_WEBHOOK_TOLERANCE_SECONDS=300` | 401 `STALE_WEBHOOK` | Provider retries with a fresh signature |
| SSE idle connection | heartbeat 15 s | `ping` frame keeps proxies from closing | Client reconnects and receives a fresh `snapshot` |
| Redis down | — | Pings still persist to PostgreSQL; geo search falls back to a `last_location_at` query with the same 60 s TTL; queue falls back to an in-process buffer; DB scanner recovers READY orders | Automatic when Redis returns |
| PostgreSQL down | — | HTTP 500 `INTERNAL_ERROR` envelope (details hidden); no partial side effects | Standard HA/failover outside the app |
| App shutdown | `server.shutdown=graceful`, 20 s | In-flight requests drain; schedulers stop | Restart reads durable state; scanner recovers READY orders |

---

## 9. Trade-offs and production hardening

| Decision | Benefit | Cost / limitation | Mitigation / next step |
|---|---|---|---|
| **PostgreSQL as single source of truth; Redis ephemeral** | Simple reasoning about correctness; Redis loss never loses orders or payments; constraints enforce invariants | Every location ping is a DB write (5 s per rider); Redis GEO read is best-effort | Batch/throttle presence writes, or use an append-only location table/partitioning at very large fleet sizes |
| **Async dispatch via Redis list + DB scanner** | HTTP `READY` latency is unaffected by rider search; failed attempts are recoverable | Queue pop is destructive (at-most-once delivery), so a crash between pop and offer creation delays dispatch | Order is only enqueued after commit; scanner re-enqueues every second; dispatch is idempotent under the order lock and partial unique index |
| **One `PENDING` offer per order, nearest-first sequentially** | No rider confusion or duplicate accept windows; simple capacity accounting | Tail latency grows if several nearest riders reject or time out (30 s each) | Parallel offers to top-K riders with first-accept-wins is the natural extension; the DB already guarantees one assignment per order and capacity per rider |
| **Row locks + conditional updates (pessimistic)** | Easy to reason about, zero oversell; correct across multiple app instances | Lock contention on very hot riders/restaurants | Transactions are short and do no remote I/O; lock ordering prevents deadlocks; riders hold at most `capacity` locks |
| **In-process SSE registry** | No extra infrastructure for a single node; simple emitter lifecycle | A second app instance cannot push to clients connected to the first | Sticky sessions per order, or Redis Pub/Sub / Streams fan-out; clients auto-reconnect and get `snapshot` |
| **`?token=<jwt>` for SSE** | Browser `EventSource` cannot set `Authorization` headers | Token can appear in access logs/history | Use TLS, short-lived tokens, or a cookie/one-time ticket in production; logs should redact query strings |
| **Stateless JWT without revocation** | No server-side session store | A stolen token is valid until TTL (24 h default) | Shorten `JWT_TTL_SECONDS`, rotate `JWT_SECRET`, add denylist/refresh tokens if needed |
| **Deterministic support rules** | Reproducible, grounded, zero inference cost/latency, fully testable | Thresholds are heuristics; does not handle open-ended chit-chat | Thresholds are configurable; an LLM could later be added strictly as a phrasing layer over the same `facts` map |
| **Eval actor hook** | Fast load/eval provisioning of 100+ riders | Bypasses registration friction by design | Disabled by default (`ENABLE_EVAL_HOOKS=false`); returns 404; never enable in production; Compose enables it explicitly for local evaluation |
| **Partial indexes** | Small indexes for hot queries (`READY` unassigned, pending offers, active rider workload) | Slight write overhead per matching row | Reviewed against query plans; revisit for very large tables |
| **`GEOSEARCH` with `GEORADIUS` fallback** | Works on Redis 6.2+ and on older Redis (including the Windows test binary) | Fallback is deprecated in Redis ≥ 6.2 | Remove once all deployments are on Redis ≥ 6.2 |
| **No remote calls inside DB transactions** | Locks are held only for local SQL; low contention | Side effects (SSE, enqueue) rely on `AfterCommit` and can fail after commit | Failures logged; scanner recovers dispatch; SSE clients resync via snapshot on reconnect |

---

## 10. Testing strategy

- **Real engines in-process.** Tests use Zonky embedded PostgreSQL 14 (Flyway applies the real `V1__init_schema.sql`) and codemonstur embedded Redis, so SQL, partial indexes, ENUMs, check constraints, Lua scripts and GEO commands are exercised for real without Docker.
- **Deterministic scheduling.** `@DynamicPropertySource` sets all scheduler intervals to one hour; tests call `DispatchWorker.drainQueue()` explicitly. READY is therefore proven to be asynchronous (no offer until the worker runs) and races are reproducible.
- **Time without sleeping.** Offer deadlines are verified to be ≈30 s after creation, then backdated with SQL so the late-accept path is tested immediately. Support thresholds are tested by backdating `accepted_at`, `ready_at`, `picked_up_at`.
- **Concurrency tests.** `CountDownLatch` releases 12–16 threads simultaneously against idempotent creation and offer acceptance; `capacity = 1` with two simultaneous accepts proves exactly one winner and no overflow.
- **Security tests.** Forged, tampered, malformed, stale and future webhooks must return 401 without touching `payment_events` or `orders`; replayed events return 200 `DUPLICATE` with a single row; RBAC/ownership and the uniform error envelope are asserted on real HTTP responses.
