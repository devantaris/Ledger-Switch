-- =====================================================================
-- Payments, attempts, refunds, idempotency keys, outbox, webhook inbox.
-- =====================================================================

CREATE TABLE merchants (
    id          UUID PRIMARY KEY,
    name        TEXT        NOT NULL,
    fee_bps     INT         NOT NULL DEFAULT 200 CHECK (fee_bps BETWEEN 0 AND 10000),
    webhook_url TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Demo merchant used by the README examples, k6 scripts and tests.
INSERT INTO merchants (id, name, fee_bps)
VALUES ('00000000-0000-0000-0000-000000000042', 'Demo Merchant 42', 200);

CREATE TABLE payments (
    id                 UUID PRIMARY KEY,
    merchant_id        UUID        NOT NULL REFERENCES merchants (id),
    merchant_reference TEXT,
    amount             BIGINT      NOT NULL CHECK (amount > 0),
    currency           CHAR(3)     NOT NULL,
    status             TEXT        NOT NULL CHECK (status IN ('CREATED', 'PROCESSING', 'AUTHORIZED', 'CAPTURED',
                                                              'PARTIALLY_REFUNDED', 'REFUNDED', 'FAILED', 'UNKNOWN')),
    capture_mode       TEXT        NOT NULL DEFAULT 'AUTOMATIC' CHECK (capture_mode IN ('AUTOMATIC', 'MANUAL')),
    fee_bps            INT         NOT NULL,
    captured_amount    BIGINT      NOT NULL DEFAULT 0,
    refunded_amount    BIGINT      NOT NULL DEFAULT 0,
    psp                TEXT,
    psp_reference      TEXT,
    failure_code       TEXT,
    version            INT         NOT NULL DEFAULT 0,   -- optimistic locking
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    captured_at        TIMESTAMPTZ,
    CONSTRAINT refund_not_more_than_captured CHECK (refunded_amount <= captured_amount),
    CONSTRAINT captured_not_more_than_amount CHECK (captured_amount <= amount)
);
CREATE INDEX payments_merchant_idx ON payments (merchant_id, created_at DESC);
CREATE INDEX payments_open_idx ON payments (status) WHERE status IN ('CREATED', 'PROCESSING', 'UNKNOWN');
CREATE INDEX payments_psp_captured_idx ON payments (psp, captured_at);

CREATE TABLE payment_attempts (
    id            UUID PRIMARY KEY,     -- also sent to the PSP as our merchant_reference
    payment_id    UUID        NOT NULL REFERENCES payments (id),
    attempt_no    INT         NOT NULL,
    psp           TEXT        NOT NULL,
    psp_reference TEXT UNIQUE,
    status        TEXT        NOT NULL CHECK (status IN ('PENDING', 'AUTHORIZED', 'CAPTURED', 'DECLINED',
                                                         'UNKNOWN', 'NOT_SENT')),
    latency_ms    INT,
    error_code    TEXT,
    poll_count    INT         NOT NULL DEFAULT 0,
    next_poll_at  TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (payment_id, attempt_no)
);
CREATE INDEX payment_attempts_poll_idx ON payment_attempts (next_poll_at) WHERE status = 'UNKNOWN';

CREATE TABLE refunds (
    id                   UUID PRIMARY KEY,   -- also the PSP-side refund idempotency key
    payment_id           UUID        NOT NULL REFERENCES payments (id),
    amount               BIGINT      NOT NULL CHECK (amount > 0),
    status               TEXT        NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
    reason               TEXT,
    psp_refund_reference TEXT UNIQUE,
    error_code           TEXT,
    poll_count           INT         NOT NULL DEFAULT 0,
    next_poll_at         TIMESTAMPTZ,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX refunds_payment_idx ON refunds (payment_id);
CREATE INDEX refunds_poll_idx ON refunds (next_poll_at) WHERE status = 'UNKNOWN';

CREATE TABLE idempotency_keys (
    merchant_id     UUID        NOT NULL,
    key             TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,        -- same key + different body -> 422
    status          TEXT        NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    resource_id     UUID,
    response_status INT,
    response        JSONB,
    locked_until    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at    TIMESTAMPTZ,
    PRIMARY KEY (merchant_id, key)
);

CREATE TABLE outbox (
    id             BIGSERIAL PRIMARY KEY,
    aggregate_type TEXT        NOT NULL,
    aggregate_id   UUID        NOT NULL,
    event_type     TEXT        NOT NULL,
    payload        JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ,                  -- NULL = not yet sent
    attempts       INT         NOT NULL DEFAULT 0,
    last_error     TEXT
);
CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;

-- Inbound PSP webhooks, deduplicated on (psp, event_id).
CREATE TABLE webhook_inbox (
    psp           TEXT        NOT NULL,
    event_id      TEXT        NOT NULL,
    event_type    TEXT        NOT NULL,
    psp_reference TEXT,
    payload       JSONB       NOT NULL,
    received_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    outcome       TEXT,
    PRIMARY KEY (psp, event_id)
);

-- Consumer-side deduplication for at-least-once Kafka delivery.
CREATE TABLE processed_events (
    consumer     TEXT        NOT NULL,
    event_id     BIGINT      NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);
