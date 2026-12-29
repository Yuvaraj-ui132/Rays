-- Rays V8: Leases and durable intent tables so outbound HTTP calls never hold DB transactions open.

-- 1. Outbox relay leases (fenced conditional updates prevent old lease owners from overwriting newer results)
ALTER TABLE outbox_events
    ADD COLUMN locked_by    VARCHAR(128),
    ADD COLUMN locked_until TIMESTAMPTZ;

CREATE INDEX idx_outbox_events_pending_lease
    ON outbox_events (next_attempt_at, created_at, id)
    WHERE status = 'PENDING';

-- 1b. Idempotency in-progress lease so crashed multi-phase endpoints can resume with the same key and hash
ALTER TABLE idempotency_keys
    ADD COLUMN in_progress_until TIMESTAMPTZ;

-- 2. Monotonic sync version on webhook endpoints + durable Hookmend sync intent table
ALTER TABLE webhook_endpoints
    ADD COLUMN sync_version BIGINT NOT NULL DEFAULT 1;

CREATE TABLE webhook_sync_ops (
    id                     UUID          PRIMARY KEY,
    merchant_id            UUID          NOT NULL REFERENCES merchants(id),
    idempotency_key_row_id UUID,
    op_type                VARCHAR(16)   NOT NULL CHECK (op_type IN ('UPSERT', 'DELETE')),
    target_endpoint_id UUID,
    url                VARCHAR(2048),
    hookmend_source_id VARCHAR(64),
    hookmend_slug      VARCHAR(41)   NOT NULL,
    sync_version       BIGINT        NOT NULL,
    status             VARCHAR(16)   NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED')),
    retry_count        INT           NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_attempt_at    TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    locked_by          VARCHAR(128),
    locked_until       TIMESTAMPTZ,
    last_error         VARCHAR(255),
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX uq_webhook_sync_ops_merchant_version
    ON webhook_sync_ops (merchant_id, sync_version);

CREATE INDEX idx_webhook_sync_ops_pending
    ON webhook_sync_ops (next_attempt_at, created_at, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_webhook_sync_ops_idem_key
    ON webhook_sync_ops (idempotency_key_row_id)
    WHERE idempotency_key_row_id IS NOT NULL;

-- 3. Durable simulator authorization dispatch table (one row per payment)
CREATE TABLE auth_dispatch_requests (
    payment_id      UUID         PRIMARY KEY REFERENCES payments(id),
    merchant_id     UUID         NOT NULL REFERENCES merchants(id),
    amount_paise    BIGINT       NOT NULL CHECK (amount_paise > 0),
    scenario        VARCHAR(64)  NOT NULL,
    request_id      VARCHAR(128) NOT NULL,
    status          VARCHAR(20)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DISPATCHED', 'DEAD_LETTER')),
    retry_count     INT          NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    max_attempts    INT          NOT NULL DEFAULT 10 CHECK (max_attempts >= 1),
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    locked_by       VARCHAR(128),
    locked_until    TIMESTAMPTZ,
    last_error      VARCHAR(255),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_auth_dispatch_pending
    ON auth_dispatch_requests (next_attempt_at, created_at, payment_id)
    WHERE status = 'PENDING';
