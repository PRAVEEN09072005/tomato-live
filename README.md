# Tomato Live

High-concurrency food-delivery order dispatch and live tracking backend built with **Java 21**, **Spring Boot 3.5**, **PostgreSQL**, and **Redis**.

A customer places an order idempotently, a payment provider confirms it through an HMAC-signed webhook, the restaurant accepts and marks it ready, and a background worker offers the order to the nearest eligible online rider with a 30-second response window. Customers watch status changes, rider location pings and a dynamically recalculated Haversine ETA over Server-Sent Events (SSE). A deterministic, tool-grounded support endpoint explains delays using only persisted facts.

- Interactive API docs (Swagger UI): <http://localhost:8080/docs>
- OpenAPI JSON: <http://localhost:8080/api-docs>
- Health: <http://localhost:8080/actuator/health>

Architecture, data model, sequence diagrams and trade-offs live in [`ARCHITECTURE.md`](ARCHITECTURE.md).

---

## 1. Quick start

### Option A — Docker Compose (PostgreSQL + Redis + app)

Requires Docker with the Compose plugin.

```bash
cp .env.example .env        # optional: tweak ports, secrets, thresholds
docker compose up --build
```

The app waits for healthy PostgreSQL (`pg_isready`) and Redis (`redis-cli ping`), applies the Flyway migration `V1__init_schema.sql`, seeds demo accounts and listens on <http://localhost:8080>. `ENABLE_EVAL_HOOKS=true` is the Compose default so the simulator/evaluators can provision actors; set it to `false` in `.env` to disable the hook (the endpoint then returns 404).

### Option B — Run locally without Docker

Prerequisites: **JDK 21+**, **PostgreSQL 14+** and **Redis 6.2+** (Redis 5.x also works through the legacy `GEORADIUS` fallback).

```bash
# 1. Create a database (example with local PostgreSQL)
createdb -U tomato tomato_live      # or: CREATE DATABASE tomato_live;

# 2. Start the app (Flyway creates all tables and types on first start)
./mvnw spring-boot:run               # Windows: mvnw.cmd spring-boot:run

# or build a jar and run it
./mvnw -DskipTests package
java -jar target/tomato-live.jar
```

The defaults expect PostgreSQL at `jdbc:postgresql://localhost:5432/tomato_live` (`tomato`/`tomato`) and Redis at `localhost:6379`. Override them with environment variables (see [Configuration](#4-configuration)) or a local `.env` exported into the shell.

On first start the app logs:

```
Demo accounts ready: customer@, restaurant@, rider@, admin@tomatolive.test
```

### 2. Demo logins

All demo accounts use the password **`Password123!`**. Seeding is idempotent and controlled by `DEMO_DATA_ENABLED` (default `true`).

| Role | Email | Notes |
|---|---|---|
| Customer | `customer@tomatolive.test` | Places and cancels orders, reads tracking/support |
| Restaurant | `restaurant@tomatolive.test` | `Tomato Live Kitchen`, `12 Tomato Lane, Bengaluru`, coordinates `12.9716, 77.5946` |
| Rider | `rider@tomatolive.test` | `capacity = 3`, `vehicle_type = BIKE` |
| Admin | `admin@tomatolive.test` | Seeded only; public registration can never create an admin |

Login and capture the JWT:

```bash
curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"customer@tomatolive.test","password":"Password123!"}'
```

Every actor JSON carries `id`, `role`, `token` and `access_token` (same JWT; HS256, 24h TTL by default). The domain actor id equals `users.id`; for a rider it is also `rider_id`, for a restaurant `restaurant_id`, for a customer `customer_id`.

---

## 3. Walking through the main flow (curl)

```bash
BASE=http://localhost:8080
CUSTOMER=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"customer@tomatolive.test","password":"Password123!"}' | jq -r .token)
RESTAURANT=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"restaurant@tomatolive.test","password":"Password123!"}' | jq -r .token)
RIDER=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"rider@tomatolive.test","password":"Password123!"}' | jq -r .token)
RESTAURANT_ID=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"restaurant@tomatolive.test","password":"Password123!"}' | jq -r .restaurant_id)
RIDER_ID=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"rider@tomatolive.test","password":"Password123!"}' | jq -r .rider_id)

# 1. Create an order (Idempotency-Key is mandatory for customers)
ORDER_ID=$(curl -s -X POST $BASE/api/orders \
  -H "Authorization: Bearer $CUSTOMER" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-$(date +%s)" \
  -d "{\"restaurant_id\":\"$RESTAURANT_ID\",\"delivery_address\":\"42 Test Avenue, Bengaluru\",
       \"delivery_lat\":12.975,\"delivery_lng\":77.598,
       \"items\":[{\"name\":\"Margherita Pizza\",\"quantity\":2,\"unit_price\":12.50}]}" | jq -r .id)

# 2. Deliver a signed payment.succeeded webhook (see section 6 for the signature recipe)
#    ... then:
# 3. Restaurant accepts and marks READY (ACCEPTED requires a verified payment)
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $RESTAURANT" \
  -H 'Content-Type: application/json' -d '{"status":"ACCEPTED"}'
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $RESTAURANT" \
  -H 'Content-Type: application/json' -d '{"status":"READY"}'

# 4. Rider goes online with a location ping (send roughly every 5 seconds while online)
curl -s -X POST $BASE/api/riders/$RIDER_ID/location -H "Authorization: Bearer $RIDER" \
  -H 'Content-Type: application/json' -d '{"lat":12.9725,"lng":77.5955}'

# 5. Async worker offers the order; the rider polls the inbox and accepts
curl -s $BASE/api/riders/$RIDER_ID/offers -H "Authorization: Bearer $RIDER"
OFFER_ID=$(curl -s $BASE/api/riders/$RIDER_ID/offers -H "Authorization: Bearer $RIDER" | jq -r '.offers[0].offer_id')
curl -s -X POST $BASE/api/riders/$RIDER_ID/offers/$OFFER_ID/accept -H "Authorization: Bearer $RIDER"

# 6. Track in another terminal (SSE; browser EventSource can pass ?token=<jwt>)
curl -N "$BASE/api/orders/$ORDER_ID/track" -H "Authorization: Bearer $CUSTOMER" \
  -H 'Accept: text/event-stream'

# 7. Rider picks up and delivers (capacity is released on DELIVERED)
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $RIDER" \
  -H 'Content-Type: application/json' -d '{"status":"PICKED_UP"}'
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $RIDER" \
  -H 'Content-Type: application/json' -d '{"status":"DELIVERED"}'
```

---

## 4. Configuration

`.env.example` documents every supported setting. Docker Compose reads `.env` automatically; when running locally, export the variables or set them in your IDE run configuration. Spring Boot relaxed binding also accepts the standard `SPRING_*` forms.

| Variable | Default | Purpose |
|---|---|---|
| `SERVER_PORT` / `APP_PORT` | `8080` | HTTP port (Compose maps `APP_PORT` → `8080`) |
| `ENABLE_EVAL_HOOKS` | `false` in `application.yml`, `true` in Compose | Exposes `POST /api/eval/actors`; when `false` the route returns 404 |
| `DEMO_DATA_ENABLED` | `true` | Seeds the four demo accounts idempotently |
| `SPRING_DATASOURCE_URL` (or `DATABASE_URL`) | `jdbc:postgresql://localhost:5432/tomato_live` | PostgreSQL JDBC URL |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | `tomato` / `tomato` | Database credentials (`POSTGRES_USER`/`POSTGRES_PASSWORD` are honoured as fallbacks) |
| `DB_POOL_SIZE` | `30` | HikariCP maximum pool size |
| `SPRING_DATA_REDIS_HOST` (or `REDIS_HOST`) | `localhost` | Redis host (`redis` inside Compose for the app) |
| `SPRING_DATA_REDIS_PORT` / `SPRING_DATA_REDIS_PASSWORD` | `6379` / empty | Redis port and optional password |
| `JWT_SECRET` | dev secret | HS256 key material (≥ 32 bytes); **change in production** |
| `JWT_TTL_SECONDS` | `86400` | JWT lifetime |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Shared HMAC-SHA256 secret for webhook signing |
| `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | `300` | Allowed `|now − t|` clock skew for webhooks |
| `DISPATCH_ENABLED` | `true` | Master switch for the background dispatch loops |
| `DISPATCH_OFFER_TIMEOUT_SECONDS` | `30` | Offer response window; late accepts conflict |
| `DISPATCH_RADIUS_KM` | `5` | Rider search radius around the restaurant |
| `DISPATCH_CANDIDATE_LIMIT` | `100` | Max GEO candidates fetched per attempt |
| `DISPATCH_POLL_INTERVAL_MS` / `DISPATCH_EXPIRY_INTERVAL_MS` / `DISPATCH_RETRY_SCAN_INTERVAL_MS` | `150` / `200` / `1000` | Worker queue drain / offer expiry sweeper / stranded-order scanner cadence |
| `DISPATCH_RETRY_WINDOW_MINUTES` | `30` | How long the scanner keeps looking for strandable READY orders |
| `DISPATCH_QUEUE_KEY` / `DISPATCH_QUEUED_SET_KEY` | `dispatch:queue` / `dispatch:queued` | Redis list and dedupe set |
| `RIDER_LOCATION_PING_SECONDS` | `5` | Recommended ping interval echoed in ping responses |
| `RIDER_ONLINE_TTL_SECONDS` | `60` | TTL of `rider:online:<id>`; expired riders are excluded from dispatch |
| `RIDER_GEO_KEY` / `RIDER_ONLINE_KEY_PREFIX` | `riders:geo` / `rider:online:` | Redis GEO key and presence key prefix |
| `RIDER_SPEED_KMH` | `20` | Average rider speed used for Haversine ETAs |
| `TRACKING_HEARTBEAT_INTERVAL_MS` | `15000` | SSE keep-alive `ping` frame interval |
| `SUPPORT_KITCHEN_PREP_DELAY_SECONDS` | `300` | Kitchen preparation delay threshold |
| `SUPPORT_TRANSIT_GRACE_SECONDS` | `60` | Grace over the baseline transit time before flagging traffic delay |
| `SUPPORT_DISPATCH_TIMEOUT_SECONDS` | `45` | Time a READY order may wait without a rider before it is a dispatch timeout |
| `SUPPORT_HANDOVER_SECONDS` | `120` | Handover allowance folded into baseline transit time |

---

## 5. API reference

All JSON uses `snake_case` field names (`spring.jackson.property-naming-strategy=SNAKE_CASE`). Errors always use one envelope:

```json
{ "error": { "code": "OFFER_EXPIRED", "message": "Offer expired before it was accepted; it has been marked EXPIRED", "details": { "offer_id": "…" } } }
```

`details` is omitted when there is nothing to add; validation failures put an array of `{field, message}` objects there.

### Authentication

| Method & path | Auth | Description |
|---|---|---|
| `POST /api/auth/register` | Public | Register `customer`, `restaurant` or `rider`. Admin self-registration is rejected with 403. Returns 201 + actor JSON with JWT. |
| `POST /api/auth/login` | Public | Email + password → actor JSON with JWT. Wrong credentials → 401 `INVALID_CREDENTIALS`. |
| `GET /api/auth/me` | Bearer | Current actor with a fresh JWT. |

Registration fields: `role`, `email`, `password` (8–72 chars), `full_name`, plus optional `capacity` (1–100, riders), `vehicle_type`, `restaurant_name`, `address`, `lat`, `lng`.

### M2 — Orders

| Method & path | Auth | Description |
|---|---|---|
| `POST /api/orders` | Customer (Admin on behalf of `customer_id`) | Creates an order in `PLACED`. Requires header `Idempotency-Key` (≤ 255 chars). Returns **201** with the canonical order JSON and header `Idempotency-Replayed: false`. A replay for the same customer+key returns the original order with `Idempotency-Replayed: true`. |
| `GET /api/orders/{id}` | Owner customer, owning restaurant, assigned rider (or any rider while `READY` and unassigned), admin | Canonical order JSON. |
| `POST /api/orders/{id}/status` | Role + state dependent | Body `{"status": "ACCEPTED" \| "READY" \| "PICKED_UP" \| "DELIVERED" \| "CANCELLED"}`. |

The order JSON **always** contains `id`, `status` and `total` (plus `payment_status`, timestamps, `rider_id` once assigned, etc.).

Request body for creation:

```json
{
  "restaurant_id": "uuid",
  "delivery_address": "42 Test Avenue, Bengaluru",
  "delivery_lat": 12.975,
  "delivery_lng": 77.598,
  "items": [{ "name": "Margherita Pizza", "quantity": 2, "unit_price": 12.50 }],
  "notes": "optional",
  "currency": "USD",
  "delivery_fee": 0
}
```

`total` is computed as `subtotal + delivery_fee` from the item line totals (`quantity × unit_price`, rounded to 2 decimals) unless an explicit `subtotal`/`total` is supplied. `items`, `notes`, `currency` and `delivery_fee` are optional.

State machine and who may trigger each transition:

| Transition | Allowed actor | Extra rule |
|---|---|---|
| `PLACED → ACCEPTED` | Restaurant of the order, admin | Requires `payment_status = SUCCEEDED` from a verified `payment.succeeded` webhook, else 409 `PAYMENT_NOT_VERIFIED` |
| `ACCEPTED → READY` | Restaurant of the order, admin | After commit, enqueues asynchronous dispatch (never in the HTTP thread) |
| `READY → PICKED_UP` | Assigned rider, admin | Requires an assigned rider (`order.rider_id`), else 409 `ORDER_NOT_AVAILABLE` |
| `PICKED_UP → DELIVERED` | Assigned rider, admin | Releases one unit of rider capacity |
| `PLACED / ACCEPTED / READY → CANCELLED` | Customer of the order, restaurant of the order, admin | Safe cancel; cancels pending offers and releases capacity if a rider was assigned. Not allowed after `PICKED_UP`. |
| anything else | — | 409 `ILLEGAL_TRANSITION` |

### M3 — Rider presence

| Method & path | Auth | Description |
|---|---|---|
| `POST /api/riders/{id}/location` | That rider, admin | Body `{"lat": number, "lng": number}`. Updates the durable rider row, `GEOADD riders:geo lng lat <riderId>`, sets `rider:online:<riderId>` with a 60 s TTL, and pushes `rider_location` SSE frames for the rider's active orders. |
| `GET /api/riders/{id}` | That rider, admin | Current workload (`active_orders`, `capacity`), latest coordinates and `last_location_at`. |

Riders are expected to ping about every 5 seconds. A rider who stops pinging disappears from dispatch as soon as `rider:online:<id>` expires (60 s), even though the historical member remains in the GEO key.

### M4 — Dispatch offers

| Method & path | Auth | Description |
|---|---|---|
| `GET /api/riders/{id}/offers` | That rider, admin | `{"offers":[{"offer_id":"…","order_id":"…", "status":"PENDING", "expires_in_seconds":…, …}]}` — only `PENDING`, unexpired offers for `READY`, unassigned orders. |
| `POST /api/riders/{id}/offers/{offerId}/accept` | That rider, admin | Transactional accept. 200 on success (body includes the updated `order` with `rider_id`). 409 `OFFER_EXPIRED` if past the 30 s deadline (offer is persisted as `EXPIRED` and the order is re-offered); 409 `OFFER_ALREADY_HANDLED` if already accepted/rejected/expired/cancelled; 409 `RIDER_CAPACITY_FULL` if the rider is at capacity (offer is marked `REJECTED` and re-offered); 409 `ORDER_NOT_AVAILABLE` if the order was cancelled or assigned elsewhere. |
| `POST /api/riders/{id}/offers/{offerId}/reject` | That rider, admin | Marks the offer `REJECTED` and asynchronously re-offers the order to the next nearest eligible rider. |

Dispatch algorithm (background only):

1. `ACCEPTED → READY` commits, then `LPUSH`es the order id onto `dispatch:queue` (deduplicated by `dispatch:queued`).
2. `DispatchWorker.drainQueue()` pops an order, locks it `FOR UPDATE`, skips it unless it is `READY` and unassigned, and locks/expires any overdue `PENDING` offer.
3. It searches `riders:geo` with `GEOSEARCH` (legacy `GEORADIUS` fallback on Redis < 6.2) within `DISPATCH_RADIUS_KM`, nearest first, filters by `rider:online:<id>` presence (one `MGET`), skips riders already offered this order, and skips riders whose `active_orders >= capacity` or that are inactive.
4. It inserts a `PENDING` offer with `expires_at = now() + 30 s`. The partial unique index `(order_id) WHERE status = 'PENDING'` allows at most one pending offer per order.
5. A sweeper marks offers past `expires_at` as `EXPIRED` and re-enqueues their orders. A retry scanner re-enqueues any `READY` unassigned order with no pending offer (covers "no rider online" and crash recovery).
6. Accepting an offer assigns the order (`orders.rider_id`, status stays `READY`) and increments `riders.active_orders` in one transaction under `order → offer → rider` row locks. Capacity is released with `GREATEST(active_orders - 1, 0)` on `DELIVERED` or a safe `CANCELLED` (when a rider was assigned).

### M5 — Live tracking (SSE)

| Method & path | Auth | Description |
|---|---|---|
| `GET /api/orders/{id}/track` | Same visibility as `GET /api/orders/{id}`; JWT via `Authorization: Bearer` or `?token=<jwt>` (for browser `EventSource`) | `text/event-stream` of unnamed `data:` frames, each a JSON object discriminated by `type`. |

Frame types:

| `type` | When | Notable fields |
|---|---|---|
| `snapshot` | Immediately on connect | `order_id`, `status`, `payment_status`, `total`, `currency`, `order`, `eta`, `timestamp` |
| `order_status` | After any committed order/payment change | Same shape as `snapshot`, with `rider_id` once assigned |
| `rider_location` | On every rider ping for an assigned `READY`/`PICKED_UP` order | `order_id`, `rider_id`, `lat`, `lng`, `distance_km`, `eta_seconds`, `eta_minutes`, `eta` |
| `ping` | Every `TRACKING_HEARTBEAT_INTERVAL_MS` (15 s) | `timestamp` |

`eta` is computed live: great-circle Haversine distance from the rider's latest coordinates to the drop-off, divided by `RIDER_SPEED_KMH` (20 km/h default), rounded up to minutes. When no rider location is available `eta.available` is `false` and ETA fields are omitted rather than invented; for `DELIVERED` the ETA is 0 (`source: "delivered"`).

### M6 — Payment webhook

| Method & path | Auth | Description |
|---|---|---|
| `POST /api/payments/webhook` | HMAC signature (no Bearer) | Accepts raw bytes. Header `X-Signature: t=<unix>,v1=<hex>` where `hex = HMAC_SHA256(PAYMENT_WEBHOOK_SECRET, ascii(t) + "." + raw_body_bytes)`. |

Verification order: parse header → reject missing/malformed header or timestamp outside ±`PAYMENT_WEBHOOK_TOLERANCE_SECONDS` (401 `STALE_WEBHOOK`) → recompute HMAC over the exact received bytes → constant-time compare with `MessageDigest.isEqual` (401 `INVALID_SIGNATURE`) → parse JSON (400 `INVALID_WEBHOOK_PAYLOAD`) → deduplicate `event_id` with `INSERT … ON CONFLICT (event_id) DO NOTHING` in the same transaction as the side effect.

- `event_id` accepts `event_id` or `id`; `type` accepts `type` or `event_type`.
- Order reference may be top-level `order_id` or nested under `data`, `data.object`, `data.object.metadata`, `data.metadata` or `metadata`.
- `payment.succeeded` requires a valid existing `order_id`; it sets `orders.payment_status = 'SUCCEEDED'`, records `payment_reference` and writes a `PAYMENT_SUCCEEDED` order event. Response: `result: "PROCESSED"`.
- Any other event type is recorded in `payment_events` with `result: "IGNORED"` and changes no order.
- A duplicate `event_id` (same or fresh timestamp) returns HTTP 200 with `duplicate: true`, `result: "DUPLICATE"` and is never re-applied.

Reference signer:

```bash
BODY='{"event_id":"evt-1","type":"payment.succeeded","order_id":"<ORDER_ID>","payment_reference":"pay_123","amount":2500}'
TS=$(date +%s)
SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac "whsec_aiopen_r2_test" -hex | awk '{print $NF}')
curl -s -X POST http://localhost:8080/api/payments/webhook \
  -H 'Content-Type: application/json' \
  -H "X-Signature: t=$TS,v1=$SIG" \
  --data-raw "$BODY"
```

### M7 — Grounded support

| Method & path | Auth | Description |
|---|---|---|
| `POST /api/support/ask` | Any authenticated actor who can view the order | Body `{"question": "Why is my order <order-id> delayed?"}` or `{"order_id": "…", "question": "…"}`. |

The order id may be supplied explicitly or embedded as a UUID in the question; without one the endpoint returns 400 `ORDER_ID_REQUIRED`. The endpoint applies the same object-level authorization as `GET /api/orders/{id}` (403 for unrelated users).

There is **no generative model call**. Three tools gather facts — `OrderLookupTool` (order, restaurant, timing columns, offer counts), `RiderAvailabilityTool` (Redis GEO + presence TTL), and `EtaCalculator`/Haversine — and explicit threshold rules choose exactly one `delay_reason`:

| `delay_reason` | Condition (evaluated on persisted/live facts only) |
|---|---|
| `NONE` | Terminal `DELIVERED`/`CANCELLED` order, or no rule below matches |
| `PAYMENT_PENDING` | `PLACED` with `payment_status != SUCCEEDED` |
| `KITCHEN_PREP_DELAY` | `PLACED` paid beyond prep threshold, or `ACCEPTED` beyond `SUPPORT_KITCHEN_PREP_DELAY_SECONDS` (300 s) since acceptance |
| `NO_RIDER_AVAILABLE` | `READY`, unassigned, no active pending offer, no expired/rejected history, and zero online riders with spare capacity within the radius |
| `DISPATCH_TIMEOUT` | `READY`, unassigned, with expired offer(s), or waiting beyond `SUPPORT_DISPATCH_TIMEOUT_SECONDS` (45 s) without being picked up |
| `TRAFFIC_OR_TRANSIT_DELAY` | `PICKED_UP` beyond baseline transit time + `SUPPORT_TRANSIT_GRACE_SECONDS` (60 s), or live rider ETA exceeding the expected remaining time + grace |

Response fields: `answer`, `order_id`, `status`, `payment_status`, `delay_reason`, `delay_minutes`, `eta_seconds`, `eta_minutes`, `tools_used`, `facts` (every underlying value the answer is rendered from), `generated_at`. If data is missing the facts say so (for example `rider_location_available: false`); the answer never fabricates it.

### Evaluation hook

| Method & path | Auth | Description |
|---|---|---|
| `POST /api/eval/actors` | None (registered as a public route) — **but returns 404 unless `ENABLE_EVAL_HOOKS=true`** | Provisions ready-to-use customer/restaurant/rider/admin actors with usable JWTs. |

Accepted forms:

```json
{"role": "rider", "capacity": 2}
{"role": "rider", "count": 10, "capacity": 3}
{"actors": [{"role": "customer"}, {"role": "restaurant", "restaurant_name": "Eval Bistro", "lat": 12.98, "lng": 77.60}]}
[{"role": "customer"}, {"role": "rider"}]
```

- A single-actor request (`{"role":"rider"}` or `count` of 1) returns the actor object directly with 201.
- Batch forms return `{"actors": [...]}` with 201; at most 500 actors per request.
- Every actor includes `id`, `actor_id`, `user_id` (all the same UUID), `role`, `email`, `token`, `access_token`, `token_type`, `expires_in`, plus role-specific ids (`customer_id`, `restaurant_id`, `rider_id`), `capacity`/`vehicle_type` for riders and `restaurant_name` for restaurants.
- Omitted emails/passwords are generated; omitted passwords default to `Password123!`. Specifying an existing email is idempotent and returns that actor.
- When disabled, validation is skipped entirely and the response is the standard 404 envelope (`NOT_FOUND`), indistinguishable from an unknown route.

### Error codes

| HTTP | Codes |
|---|---|
| 400 | `VALIDATION_ERROR`, `INVALID_REQUEST`, `INVALID_PARAMETER`, `INVALID_WEBHOOK_PAYLOAD`, `ORDER_ID_REQUIRED` |
| 401 | `UNAUTHORIZED`, `INVALID_CREDENTIALS`, `INVALID_SIGNATURE`, `STALE_WEBHOOK` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND`, `RIDER_NOT_FOUND`, `OFFER_NOT_FOUND` |
| 405 / 415 | `METHOD_NOT_ALLOWED` / `UNSUPPORTED_MEDIA_TYPE` |
| 409 | `ILLEGAL_TRANSITION`, `PAYMENT_NOT_VERIFIED`, `DATA_CONFLICT`, `EMAIL_ALREADY_REGISTERED`, `OFFER_EXPIRED`, `OFFER_ALREADY_HANDLED`, `ORDER_NOT_AVAILABLE`, `RIDER_CAPACITY_FULL` |
| 500 | `INTERNAL_ERROR` (generic message, details never leaked) |

---

## 6. Standalone load simulator (200 orders / 100 moving riders)

`scripts/simulate.py` is a dependency-free Python 3 program that drives a running backend exclusively through the public HTTP API:

- logs in as the demo customer and restaurant;
- provisions 100 rider actors (through `POST /api/eval/actors` when `ENABLE_EVAL_HOOKS=true`, otherwise falls back to `POST /api/auth/register`);
- pings each rider's moving GPS position on a 5-second loop and polls `GET /api/riders/{id}/offers`;
- accepts offers (with a configurable shard rejecting to exercise re-offers), then advances accepted orders `PICKED_UP → DELIVERED`;
- concurrently places 200 orders, delivering HMAC-signed `payment.succeeded` webhooks and moving each order to `ACCEPTED → READY`;
- reports counters, conflicts, final order statuses and exits `0` only when all orders reach `DELIVERED` before the timeout.

```bash
# after starting the backend (Compose sets ENABLE_EVAL_HOOKS=true)
python scripts/simulate.py --base-url http://localhost:8080
./scripts/simulate                       # POSIX launcher
.\scripts\simulate.ps1                   # Windows PowerShell launcher
```

Useful options: `--orders 200 --riders 100 --capacity 3 --reject-rate 0.10 --workers 16 --timeout 180 --ping-interval 5 --poll-interval 0.5 --webhook-secret whsec_aiopen_r2_test --seed 42 --no-eval-hooks`.

> Run it against a fresh or disposable database: it creates one order per submission plus rider accounts, and offers are dispatched by the live background worker (default 30 s offer timeout, 150 ms poll).

---

## 7. Tests

```bash
./mvnw test            # Windows: mvnw.cmd test
```

The integration tests boot the full Spring application on a random port against **real PostgreSQL** (Zonky embedded PostgreSQL 14, Flyway migrates on startup) and a **real Redis** (codemonstur embedded Redis) — no Docker required. Platform-specific PostgreSQL binaries are pulled in by Maven OS profiles (`embedded-pg-windows`, `embedded-pg-linux`, explicit `-Pembedded-pg-macos`). The first run therefore downloads the PostgreSQL/Redis test binaries. Background schedulers are configured with very long intervals in tests so dispatch is deterministic and the worker is invoked explicitly.

| Test class | Covers |
|---|---|
| `orders/OrderLifecycleIntegrationTest` | M1 + M2: sequential and 12-thread concurrent duplicate `Idempotency-Key` (one order, one creator, 11 replays), payment-gated `PLACED → ACCEPTED`, illegal transitions 409, safe cancellation, RBAC/ownership, validation envelopes, admin self-registration rejection |
| `payment/PaymentWebhookIntegrationTest` | M6: missing/forged/tampered/malformed signatures, ±300 s stale/future timestamps, no DB writes on rejected deliveries, nested provider envelopes, verified `payment.succeeded` gating, replay dedupe (including re-signed with fresh `t`), ignored non-payment events |
| `dispatch/DispatchConcurrencyIntegrationTest` | M4: READY only enqueues (no offer until the worker runs), 16-thread same-offer accept race (exactly one 200), concurrent capacity overflow race (`capacity=1`, one winner, one 409 `RIDER_CAPACITY_FULL`), late accept after the 30 s window (`EXPIRED` persisted, 409 `OFFER_EXPIRED`, re-offer to next rider), safe cancellation releasing capacity and cancelling pending offers |
| `tracking/TrackingAndSupportIntegrationTest` | M5: SSE snapshot/order_status/rider_location frames, named vs `?token=` auth, Haversine ETA decreasing as the rider approaches, delivered ETA = 0, capacity release. M7: all six `delay_reason` outcomes from order/location/offer facts, RBAC and `ORDER_ID_REQUIRED` |
| `eval/SecurityDocsAndEvalIntegrationTest` | `/docs` + `/api-docs` availability, eval hook single/count/array provisioning and usable tokens, validation errors |
| `eval/EvalActorControllerTest` | Unit test: disabled eval hook returns 404 without touching accounts |

---

## 8. Milestone checklist

- [x] **M1 — Auth, JWT, RBAC, validation, error envelope.** Stateless HS256 JWT filter; roles `customer`/`restaurant`/`rider`/`admin`; BCrypt passwords; strict Jakarta Bean Validation; `@RestControllerAdvice` + security entry point/access-denied handlers producing `{ "error": { "code", "message", "details" } }`; public registration cannot create admins; demo accounts seeded; `/docs` Swagger UI.
- [x] **M2 — Idempotent orders + strict state machine.** Customer-scoped `Idempotency-Key` via unique constraint + `INSERT … ON CONFLICT DO NOTHING` returning the original order; `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` enforced inside transactions with `SELECT … FOR UPDATE`; safe cancellation only before `PICKED_UP`; illegal transitions return 409 `ILLEGAL_TRANSITION`; order JSON always includes `id`, `status`, `total`; audit rows in `order_events`.
- [x] **M3 — Rider location + presence.** `GEOADD riders:geo`, 60 s TTL `rider:online:<id>`, durable last position, expired riders excluded from candidate selection via `MGET`; 5 s ping contract.
- [x] **M4 — Async dispatch, offers, capacity.** READY only enqueues (atomic Lua `SADD`+`LPUSH`, `RPOP`+`SREM`); worker picks nearest online rider with `active_orders < capacity`; 30 s offers; re-offer on reject/expiry/timeout/capacity; accept under `order → offer → rider` `FOR UPDATE` locks plus atomic conditional `UPDATE`s and DB `CHECK` constraints; zero double assignment or capacity overflow; capacity released with `GREATEST(active_orders - 1, 0)` on `DELIVERED` and safe `CANCELLED`; expiry sweeper and stranded-order retry scanner.
- [x] **M5 — SSE tracking.** `/api/orders/{id}/track` emits `snapshot`, `order_status`, `rider_location` and heartbeat `ping` frames; dynamic Haversine ETA from the latest rider ping; `?token=` support for `EventSource`.
- [x] **M6 — Payment webhooks.** Raw-byte body, `X-Signature: t=<unix>,v1=<hex>`, HMAC-SHA256 with `PAYMENT_WEBHOOK_SECRET` (default `whsec_aiopen_r2_test`), ±300 s skew, `MessageDigest.isEqual`, transactional `event_id` dedupe in `payment_events`, `PLACED → ACCEPTED` strictly gated on verified `payment.succeeded`.
- [x] **M7 — Grounded support.** `/api/support/ask` answered exclusively from order/dispatch/offer DB rows, Redis rider availability, and Haversine calculations; returns `delay_reason` ∈ `NONE`, `PAYMENT_PENDING`, `KITCHEN_PREP_DELAY`, `NO_RIDER_AVAILABLE`, `DISPATCH_TIMEOUT`, `TRAFFIC_OR_TRANSIT_DELAY`.
- [x] **Eval & ops.** Feature-gated `POST /api/eval/actors`, `docker-compose.yml` (PostgreSQL 16 + Redis 7 + app), `Dockerfile`, `.env.example`, Maven wrapper, load simulator, integration tests, `ARCHITECTURE.md`.

---

## 9. Project layout

```
pom.xml                                   Spring Boot 3.5 / Java 21 build
mvnw, mvnw.cmd, .mvn/wrapper/             Maven wrapper (3.9.16)
docker-compose.yml, Dockerfile            Containerised stack
.env.example                              Documented settings
ARCHITECTURE.md                           Diagrams, invariants, trade-offs
scripts/simulate.py, simulate, simulate.ps1   Standalone HTTP load simulator
src/main/resources/
  application.yml                         Default configuration
  db/migration/V1__init_schema.sql        ENUMs, tables, partial indexes, constraints
src/main/java/com/tomatolive/
  auth/                                   Registration, login, JWT, data seeder
  common/                                 Error envelope, error codes, Haversine, after-commit hook
  config/                                 Security, OpenAPI, typed properties
  orders/                                 Order creation, idempotency, state machine
  rider/                                  Location pings, GEO/presence, offer inbox/accept/reject API
  dispatch/                               Async queue, worker, dispatch + offer transactions
  tracking/                               SSE fan-out and ETA calculator
  payment/                                Signed webhook processing and dedupe
  support/                                Order lookup / rider availability tools and delay rules
  eval/                                   Feature-gated actor provisioning
src/test/java/com/tomatolive/             Integration and unit tests
```

---

## 10. Operational notes

- **Schedulers.** `drainQueue` (150 ms), `expireOverdueOffers` (200 ms), `requeueStrandedOrders` (1 s) and the SSE `heartbeat` (15 s) are `@Scheduled` loops with 4 scheduler threads. All are idempotent and safe to run on every instance.
- **Redis outage.** Rider pings still persist to PostgreSQL and dispatch falls back to a last-seen query with the same 60 s TTL; the dispatch queue degrades to a JVM-local buffer, and the database retry scanner recovers READY orders. SSE fan-out is in-process.
- **Graceful shutdown.** `server.shutdown=graceful` with a 20 s phase timeout; Hikari pool defaults to 30 connections (`DB_POOL_SIZE`).
- **OpenAPI docs.** Annotated controllers drive `/api-docs` and `/docs`; bearer JWT can be pasted via the **Authorize** button in Swagger UI. The webhook endpoint is documented with its signature scheme.
- **Windows note.** Embedded Redis on Windows is an older 5.x build, so the code tries `GEOSEARCH` first and transparently falls back to `GEORADIUS`; production Redis 6.2+ uses `GEOSEARCH`. That 5.x build's `INFO` payload (backslash paths) also trips Spring Boot's Redis health indicator on Windows, so `/actuator/health` can return 503 when a local jar is pointed at embedded Redis; the API itself is unaffected. Docker Compose uses Redis 7 and reports `UP`.

---

## 11. AI usage log

- **Runtime product feature (M7):** `/api/support/ask` intentionally **does not call an LLM**. The "AI" layer is a deterministic planner over three tools (`OrderLookupTool`, `RiderAvailabilityTool`, `EtaCalculator`/Haversine). The same facts always produce the same `delay_reason`, `delay_minutes`, `eta_seconds` and rendered `answer`, every sentence maps to a value in `facts`, and unknown data is reported as unavailable. This avoids hallucinated ETAs or policy promises and makes the endpoint unit/integration-testable.
- **Development:** This codebase was built with the help of an AI coding assistant (OpenCode) for scaffolding, implementation, test authoring and documentation. All behaviour is verified by the embedded PostgreSQL/Redis integration suite (`mvnw test`).
