CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- 1. Core actor identity table (shared UUID with role-specific tables)
CREATE TABLE users (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    role        VARCHAR(20)  NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    name        VARCHAR(120) NOT NULL,
    email       VARCHAR(180) UNIQUE,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- 2. Restaurant profile (1:1 with users.id where role = 'RESTAURANT')
CREATE TABLE restaurants (
    id          UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name        VARCHAR(120)     NOT NULL,
    lat         DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng         DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    created_at  TIMESTAMPTZ      NOT NULL DEFAULT NOW()
);

-- 3. Rider profile & live capacity state (1:1 with users.id where role = 'RIDER')
CREATE TABLE riders (
    id                  UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    capacity            INT              NOT NULL DEFAULT 2 CHECK (capacity > 0),
    active_order_count  INT              NOT NULL DEFAULT 0,
    status              VARCHAR(20)      NOT NULL DEFAULT 'OFFLINE'
                        CHECK (status IN ('ONLINE', 'OFFLINE')),
    last_lat            DOUBLE PRECISION CHECK (last_lat IS NULL OR last_lat BETWEEN -90 AND 90),
    last_lng            DOUBLE PRECISION CHECK (last_lng IS NULL OR last_lng BETWEEN -180 AND 180),
    last_seen_at        TIMESTAMPTZ,
    updated_at          TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_rider_capacity_bounds
        CHECK (active_order_count >= 0 AND active_order_count <= capacity)
);

-- 4. Orders with state machine, payment gate, and idempotency key
CREATE TABLE orders (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id       UUID             NOT NULL REFERENCES users(id),
    restaurant_id     UUID             NOT NULL REFERENCES restaurants(id),
    rider_id          UUID             REFERENCES riders(id),
    status            VARCHAR(20)      NOT NULL DEFAULT 'PLACED'
                      CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    payment_status    VARCHAR(20)      NOT NULL DEFAULT 'PENDING'
                      CHECK (payment_status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    total             NUMERIC(12, 2)   NOT NULL CHECK (total >= 0),
    items             JSONB            NOT NULL DEFAULT '[]'::jsonb,
    delivery_lat      DOUBLE PRECISION NOT NULL CHECK (delivery_lat BETWEEN -90 AND 90),
    delivery_lng      DOUBLE PRECISION NOT NULL CHECK (delivery_lng BETWEEN -180 AND 180),
    delivery_address  TEXT,
    idempotency_key   VARCHAR(128)     NOT NULL,
    placed_at         TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    paid_at           TIMESTAMPTZ,
    accepted_at       TIMESTAMPTZ,
    ready_at          TIMESTAMPTZ,
    picked_up_at      TIMESTAMPTZ,
    delivered_at      TIMESTAMPTZ,
    cancelled_at      TIMESTAMPTZ,
    cancel_reason     TEXT,
    updated_at        TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    version           BIGINT           NOT NULL DEFAULT 0,
    CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key)
);

CREATE INDEX idx_orders_status ON orders (status);
CREATE INDEX idx_orders_rider_active ON orders (rider_id) WHERE status IN ('READY', 'PICKED_UP');
CREATE INDEX idx_orders_customer ON orders (customer_id, placed_at DESC);

-- 5. Dispatch offers with database-enforced single-winner invariant
CREATE TABLE dispatch_offers (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id         UUID             NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id         UUID             NOT NULL REFERENCES riders(id),
    status           VARCHAR(20)      NOT NULL DEFAULT 'PENDING'
                     CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'SUPERSEDED')),
    attempt_number   INT              NOT NULL DEFAULT 1,
    distance_meters  DOUBLE PRECISION,
    offered_at       TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    expires_at       TIMESTAMPTZ      NOT NULL,
    responded_at     TIMESTAMPTZ,
    CONSTRAINT uq_dispatch_offers_order_rider UNIQUE (order_id, rider_id)
);

-- At most ONE accepted offer per order (hard guarantee against double assignment)
CREATE UNIQUE INDEX uq_dispatch_offers_one_accepted_per_order
    ON dispatch_offers (order_id)
    WHERE status = 'ACCEPTED';

-- At most ONE live pending offer per order (prevents parallel dispatch overlap)
CREATE UNIQUE INDEX uq_dispatch_offers_one_pending_per_order
    ON dispatch_offers (order_id)
    WHERE status = 'PENDING';

-- Fast lookup for GET /api/riders/:id/offers
CREATE INDEX idx_dispatch_offers_rider_pending
    ON dispatch_offers (rider_id, expires_at)
    WHERE status = 'PENDING';

-- Fast lookup for 30-second expiry sweeper
CREATE INDEX idx_dispatch_offers_pending_expires
    ON dispatch_offers (expires_at)
    WHERE status = 'PENDING';

-- 6. Payment webhook audit log (PK on provider event id prevents replay processing)
CREATE TABLE payment_events (
    id           VARCHAR(128) PRIMARY KEY,
    order_id     UUID           NOT NULL REFERENCES orders(id),
    event_type   VARCHAR(64)    NOT NULL,
    amount       NUMERIC(12, 2) NOT NULL,
    payload      JSONB          NOT NULL,
    received_at  TIMESTAMPTZ    NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_events_order ON payment_events (order_id);

-- 7. Immutable order transition timeline (powers M7 AI Support delay diagnostics)
CREATE TABLE order_status_events (
    id           BIGSERIAL PRIMARY KEY,
    order_id     UUID        NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    from_status  VARCHAR(20),
    to_status    VARCHAR(20) NOT NULL,
    actor_id     UUID,
    actor_role   VARCHAR(20),
    reason       TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_status_events_order ON order_status_events (order_id, created_at DESC);
