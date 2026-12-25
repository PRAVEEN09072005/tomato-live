-- ============================================================================
-- Tomato Live — initial schema (PostgreSQL 14+)
-- PostgreSQL is the source of truth. Redis is only used for ephemeral presence,
-- geospatial discovery and the asynchronous dispatch queue.
-- ============================================================================

-- ---------------------------------------------------------------------------
-- Enumerated domain types
-- ---------------------------------------------------------------------------
CREATE TYPE user_role AS ENUM ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN');

CREATE TYPE order_status AS ENUM (
    'PLACED',      -- order created, waiting for restaurant acceptance + payment
    'ACCEPTED',    -- restaurant accepted AND payment verified
    'READY',       -- food ready, waiting for rider pickup; dispatch is active
    'PICKED_UP',   -- rider collected the order; cancellation is no longer safe
    'DELIVERED',   -- completed
    'CANCELLED'    -- safely cancelled before PICKED_UP
);

CREATE TYPE payment_status AS ENUM ('PENDING', 'SUCCEEDED', 'FAILED');

CREATE TYPE offer_status AS ENUM ('PENDING', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'CANCELLED');

-- ---------------------------------------------------------------------------
-- Identity & RBAC
-- Domain actor ids are deliberately equal to users.id. A rider's user id is
-- also its riders.user_id, which keeps JWT subjects and URL ids unambiguous.
-- ---------------------------------------------------------------------------
CREATE TABLE users (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email         VARCHAR(254) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    full_name     VARCHAR(120) NOT NULL,
    role          user_role NOT NULL,
    enabled       BOOLEAN NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Case-insensitive unique email.
CREATE UNIQUE INDEX uq_users_email_lower ON users (lower(email));
CREATE INDEX idx_users_role ON users (role);

CREATE TABLE customer_profiles (
    user_id         UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    default_address TEXT,
    default_lat     DOUBLE PRECISION,
    default_lng     DOUBLE PRECISION,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE restaurant_profiles (
    user_id           UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name              VARCHAR(140) NOT NULL,
    address           TEXT NOT NULL,
    lat               DOUBLE PRECISION NOT NULL,
    lng               DOUBLE PRECISION NOT NULL,
    prep_time_seconds INTEGER NOT NULL DEFAULT 300 CHECK (prep_time_seconds BETWEEN 0 AND 86400),
    is_open           BOOLEAN NOT NULL DEFAULT TRUE,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE riders (
    user_id          UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    capacity         INTEGER NOT NULL DEFAULT 3 CHECK (capacity BETWEEN 1 AND 100),
    active_orders    INTEGER NOT NULL DEFAULT 0,
    vehicle_type     VARCHAR(32) NOT NULL DEFAULT 'BIKE',
    current_lat      DOUBLE PRECISION,
    current_lng      DOUBLE PRECISION,
    last_location_at TIMESTAMPTZ,
    is_active        BOOLEAN NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Defence in depth: even a buggy UPDATE cannot overflow rider capacity.
    CONSTRAINT chk_riders_capacity_not_exceeded CHECK (active_orders >= 0 AND active_orders <= capacity)
);

-- ---------------------------------------------------------------------------
-- Orders
-- ---------------------------------------------------------------------------
CREATE TABLE orders (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id       UUID NOT NULL REFERENCES customer_profiles(user_id),
    restaurant_id     UUID NOT NULL REFERENCES restaurant_profiles(user_id),
    rider_id          UUID REFERENCES riders(user_id),
    status            order_status NOT NULL DEFAULT 'PLACED',
    payment_status    payment_status NOT NULL DEFAULT 'PENDING',
    payment_reference VARCHAR(255),
    subtotal          NUMERIC(12, 2) NOT NULL CHECK (subtotal >= 0),
    delivery_fee      NUMERIC(12, 2) NOT NULL DEFAULT 0 CHECK (delivery_fee >= 0),
    total             NUMERIC(12, 2) NOT NULL CHECK (total >= 0),
    currency          VARCHAR(3) NOT NULL DEFAULT 'USD',
    items             JSONB NOT NULL DEFAULT '[]'::jsonb,
    delivery_address  TEXT NOT NULL,
    delivery_lat      DOUBLE PRECISION NOT NULL CHECK (delivery_lat BETWEEN -90 AND 90),
    delivery_lng      DOUBLE PRECISION NOT NULL CHECK (delivery_lng BETWEEN -180 AND 180),
    notes             TEXT,
    idempotency_key   VARCHAR(255) NOT NULL,
    accepted_at       TIMESTAMPTZ,
    ready_at          TIMESTAMPTZ,
    picked_up_at      TIMESTAMPTZ,
    delivered_at      TIMESTAMPTZ,
    cancelled_at      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key),
    CONSTRAINT chk_orders_total CHECK (total = subtotal + delivery_fee)
);

CREATE INDEX idx_orders_customer_created
    ON orders (customer_id, created_at DESC);

CREATE INDEX idx_orders_restaurant_open
    ON orders (restaurant_id, created_at DESC)
    WHERE status IN ('PLACED', 'ACCEPTED', 'READY');

-- A rider's live workload (READY = assigned but not yet picked up, PICKED_UP = in transit).
CREATE INDEX idx_orders_rider_active
    ON orders (rider_id)
    WHERE rider_id IS NOT NULL AND status IN ('READY', 'PICKED_UP');

-- Fast lookup of READY orders waiting for dispatch.
CREATE INDEX idx_orders_ready_unassigned
    ON orders (ready_at)
    WHERE status = 'READY' AND rider_id IS NULL;

-- Restaurant dashboards / payment-pending support queries.
CREATE INDEX idx_orders_placed_unpaid
    ON orders (created_at)
    WHERE status = 'PLACED' AND payment_status <> 'SUCCEEDED';

-- ---------------------------------------------------------------------------
-- Audit trail for every order state change / dispatch event
-- ---------------------------------------------------------------------------
CREATE TABLE order_events (
    id          BIGSERIAL PRIMARY KEY,
    order_id    UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event_type  VARCHAR(64) NOT NULL,
    from_status order_status,
    to_status   order_status,
    actor_id    UUID,
    actor_role  user_role,
    details     JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_order_events_order_id_desc ON order_events (order_id, id DESC);
CREATE INDEX idx_order_events_type_created ON order_events (event_type, created_at DESC);

-- ---------------------------------------------------------------------------
-- Dispatch offers (one active PENDING offer per order)
-- ---------------------------------------------------------------------------
CREATE TABLE dispatch_offers (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id     UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id     UUID NOT NULL REFERENCES riders(user_id),
    status       offer_status NOT NULL DEFAULT 'PENDING',
    expires_at   TIMESTAMPTZ NOT NULL,
    responded_at TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- A rider is offered a given order at most once; re-offers go to the next rider.
    CONSTRAINT uq_dispatch_offers_order_rider UNIQUE (order_id, rider_id)
);

-- Concurrency invariant: at most one PENDING offer per order, enforced by the DB.
CREATE UNIQUE INDEX uq_dispatch_offers_one_pending_per_order
    ON dispatch_offers (order_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_dispatch_offers_rider_pending
    ON dispatch_offers (rider_id, created_at DESC)
    WHERE status = 'PENDING';

CREATE INDEX idx_dispatch_offers_pending_expiry
    ON dispatch_offers (expires_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_dispatch_offers_order_created
    ON dispatch_offers (order_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- Verified payment webhook inbox (deduplication by provider event id)
-- ---------------------------------------------------------------------------
CREATE TABLE payment_events (
    event_id            VARCHAR(255) PRIMARY KEY,
    order_id            UUID REFERENCES orders(id) ON DELETE SET NULL,
    event_type          VARCHAR(100) NOT NULL,
    payload             JSONB NOT NULL,
    signature_timestamp BIGINT NOT NULL,
    processing_result   VARCHAR(32) NOT NULL DEFAULT 'PROCESSED',
    received_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at        TIMESTAMPTZ
);

CREATE INDEX idx_payment_events_order
    ON payment_events (order_id, received_at DESC)
    WHERE order_id IS NOT NULL;

CREATE INDEX idx_payment_events_order_succeeded
    ON payment_events (order_id)
    WHERE event_type = 'payment.succeeded';
