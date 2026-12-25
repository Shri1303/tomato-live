CREATE TABLE support_delay_classifications (
    id              BIGSERIAL PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    actor_id        UUID         NOT NULL,
    question        TEXT         NOT NULL,
    order_status    VARCHAR(20)  NOT NULL,
    delay_reason    VARCHAR(40)  NOT NULL,
    is_delayed      BOOLEAN      NOT NULL,
    delay_minutes   INT          NOT NULL DEFAULT 0,
    ops_summary     TEXT         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_support_delay_classifications_order
    ON support_delay_classifications (order_id, created_at DESC);

CREATE INDEX idx_support_delay_classifications_reason
    ON support_delay_classifications (delay_reason, created_at DESC);
