-- Order Fulfillment Engine - Initial Schema
-- Money is stored as BIGINT paise. Timestamps are TIMESTAMPTZ.

CREATE TABLE inventory (
    sku              TEXT        PRIMARY KEY,
    name             TEXT        NOT NULL,
    unit_price_paise BIGINT      NOT NULL CHECK (unit_price_paise >= 0),
    on_hand          INTEGER     NOT NULL CHECK (on_hand >= 0),
    reserved         INTEGER     NOT NULL CHECK (reserved >= 0),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_inventory_reserved_le_on_hand CHECK (reserved <= on_hand)
);

CREATE TABLE orders (
    id              UUID        PRIMARY KEY,
    customer_id     TEXT        NOT NULL,
    idempotency_key TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN (
                        'CREATED',
                        'STOCK_RESERVED',
                        'PAYMENT_PENDING',
                        'PAID',
                        'SHIPPED',
                        'FAILED',
                        'CANCELLED'
                    )),
    total_paise     BIGINT      NOT NULL CHECK (total_paise >= 0),
    payment_ref     TEXT        UNIQUE,
    failure_reason  TEXT,
    expires_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key)
);

CREATE INDEX idx_orders_status_created_at
    ON orders (status, created_at DESC);

CREATE INDEX idx_orders_expires_at_active
    ON orders (expires_at)
    WHERE status IN ('STOCK_RESERVED', 'PAYMENT_PENDING');

CREATE TABLE order_items (
    order_id         UUID    NOT NULL REFERENCES orders (id),
    sku              TEXT    NOT NULL REFERENCES inventory (sku),
    quantity         INTEGER NOT NULL CHECK (quantity > 0),
    unit_price_paise BIGINT  NOT NULL CHECK (unit_price_paise >= 0),
    PRIMARY KEY (order_id, sku)
);

CREATE TABLE order_reservations (
    order_id   UUID        NOT NULL REFERENCES orders (id),
    sku        TEXT        NOT NULL REFERENCES inventory (sku),
    quantity   INTEGER     NOT NULL CHECK (quantity > 0),
    status     TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'CONFIRMED', 'RELEASED', 'CONSUMED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (order_id, sku)
);

CREATE TABLE payment_events (
    provider     TEXT        NOT NULL,
    event_id     TEXT        NOT NULL,
    order_id     UUID        NOT NULL REFERENCES orders (id),
    event_type   TEXT        NOT NULL,
    payload      JSONB       NOT NULL,
    payload_hash TEXT        NOT NULL,
    outcome      TEXT        NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (provider, event_id)
);

CREATE INDEX idx_payment_events_order_id
    ON payment_events (order_id);

CREATE TABLE shipments (
    id              UUID        PRIMARY KEY,
    order_id        UUID        NOT NULL UNIQUE REFERENCES orders (id),
    carrier         TEXT        NOT NULL,
    tracking_number TEXT        NOT NULL UNIQUE,
    label_url       TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE jobs (
    id          UUID        PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    job_type    TEXT        NOT NULL CHECK (job_type IN (
                    'CREATE_SHIPPING_LABEL',
                    'SEND_NOTIFICATION',
                    'REFUND_PAYMENT'
                )),
    status      TEXT        NOT NULL CHECK (status IN (
                    'PENDING',
                    'RUNNING',
                    'SUCCEEDED',
                    'DEAD'
                )),
    attempts    INTEGER     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_run_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    lease_until TIMESTAMPTZ,
    last_error  TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_jobs_order_type UNIQUE (order_id, job_type)
);

CREATE INDEX idx_jobs_status_next_run_at
    ON jobs (status, next_run_at)
    WHERE status IN ('PENDING', 'RUNNING');

CREATE INDEX idx_jobs_order_id
    ON jobs (order_id);

CREATE TABLE outbox_events (
    id           BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_id       UUID        NOT NULL REFERENCES jobs (id),
    available_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_events_unpublished
    ON outbox_events (available_at, id)
    WHERE published_at IS NULL;

CREATE TABLE order_event_logs (
    id          BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    event_type  TEXT        NOT NULL,
    from_status TEXT        CHECK (from_status IS NULL OR from_status IN (
                    'CREATED',
                    'STOCK_RESERVED',
                    'PAYMENT_PENDING',
                    'PAID',
                    'SHIPPED',
                    'FAILED',
                    'CANCELLED'
                )),
    to_status   TEXT        NOT NULL CHECK (to_status IN (
                    'CREATED',
                    'STOCK_RESERVED',
                    'PAYMENT_PENDING',
                    'PAID',
                    'SHIPPED',
                    'FAILED',
                    'CANCELLED'
                )),
    actor       TEXT        NOT NULL,
    details     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_event_logs_order_id
    ON order_event_logs (order_id, id);

-- Enforce append-only semantics on order_event_logs
CREATE FUNCTION prevent_order_event_log_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'order_event_logs is append-only: % is not allowed', TG_OP;
END;
$$;

CREATE TRIGGER trg_order_event_logs_no_update_delete
    BEFORE UPDATE OR DELETE ON order_event_logs
    FOR EACH ROW
    EXECUTE FUNCTION prevent_order_event_log_mutation();

CREATE TRIGGER trg_order_event_logs_no_truncate
    BEFORE TRUNCATE ON order_event_logs
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_order_event_log_mutation();
