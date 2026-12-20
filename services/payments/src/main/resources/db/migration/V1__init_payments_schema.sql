-- Rayspay Payments V1: Merchants, Hashed API Keys, Payments State Machine, Audit, Idempotency, Outbox

CREATE TABLE merchants (
    id         UUID         PRIMARY KEY,
    name       VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE api_keys (
    id          UUID        PRIMARY KEY,
    merchant_id UUID        NOT NULL REFERENCES merchants(id),
    key_prefix  VARCHAR(32) NOT NULL UNIQUE,
    key_hash    CHAR(64)    NOT NULL UNIQUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at  TIMESTAMPTZ
);

CREATE INDEX idx_api_keys_merchant_id ON api_keys (merchant_id);

CREATE TABLE payments (
    id                        UUID         PRIMARY KEY,
    merchant_id               UUID         NOT NULL REFERENCES merchants(id),
    merchant_reference        VARCHAR(128),
    amount_paise              BIGINT       NOT NULL CHECK (amount_paise > 0),
    currency                  CHAR(3)      NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    status                    VARCHAR(20)  NOT NULL CHECK (status IN ('created', 'authorized', 'captured', 'failed', 'refunded')),
    ledger_capture_journal_id UUID,
    ledger_refund_journal_id  UUID,
    failure_reason            VARCHAR(500),
    version                   BIGINT       NOT NULL DEFAULT 0,
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_payments_merchant_reference UNIQUE (merchant_id, merchant_reference)
);

CREATE INDEX idx_payments_merchant_status ON payments (merchant_id, status, created_at DESC);

CREATE OR REPLACE FUNCTION enforce_payment_status_transition()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = NEW.status THEN
        RETURN NEW;
    END IF;

    IF (OLD.status = 'created' AND NEW.status IN ('authorized', 'failed'))
       OR (OLD.status = 'authorized' AND NEW.status IN ('captured', 'failed'))
       OR (OLD.status = 'captured' AND NEW.status = 'refunded') THEN
        RETURN NEW;
    END IF;

    RAISE EXCEPTION 'Illegal payment status transition from % to % for payment %',
        OLD.status, NEW.status, OLD.id
        USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_enforce_payment_status_transition
    BEFORE UPDATE OF status ON payments
    FOR EACH ROW
    EXECUTE FUNCTION enforce_payment_status_transition();

CREATE TABLE payment_events (
    id          UUID         PRIMARY KEY,
    payment_id  UUID         NOT NULL REFERENCES payments(id),
    actor       VARCHAR(128) NOT NULL,
    from_status VARCHAR(20)  CHECK (from_status IS NULL OR from_status IN ('created', 'authorized', 'captured', 'failed', 'refunded')),
    to_status   VARCHAR(20)  NOT NULL CHECK (to_status IN ('created', 'authorized', 'captured', 'failed', 'refunded')),
    reason      VARCHAR(500) NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_events_payment_id ON payment_events (payment_id, created_at ASC);

CREATE OR REPLACE FUNCTION prevent_payment_events_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'payment_events is append-only; % operations are forbidden', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_prevent_payment_events_update_delete
    BEFORE UPDATE OR DELETE ON payment_events
    FOR EACH ROW
    EXECUTE FUNCTION prevent_payment_events_mutation();

CREATE TRIGGER trg_prevent_payment_events_truncate
    BEFORE TRUNCATE ON payment_events
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_payment_events_mutation();

CREATE TABLE idempotency_keys (
    id              UUID         PRIMARY KEY,
    merchant_id     UUID         NOT NULL REFERENCES merchants(id),
    key             VARCHAR(128) NOT NULL,
    request_hash    CHAR(64)     NOT NULL,
    response_status INT,
    response_body   JSONB,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_idempotency_keys_merchant_key UNIQUE (merchant_id, key)
);

CREATE INDEX idx_idempotency_keys_expires_at ON idempotency_keys (expires_at);

CREATE TABLE outbox_events (
    id              UUID        PRIMARY KEY,
    aggregate_type  VARCHAR(64) NOT NULL,
    aggregate_id    UUID        NOT NULL,
    event_type      VARCHAR(64) NOT NULL,
    payload         JSONB       NOT NULL,
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'DEAD_LETTER')),
    retry_count     INT         NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_events_pending_relay
    ON outbox_events (next_attempt_at)
    WHERE status = 'PENDING';
