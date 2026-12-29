-- Rays V9: Durable ledger_ops table for non-transactional capture, auto-capture, and refund.
-- Keeps the 5 public payments.status values unchanged.
-- NEEDS_REVIEW stays in the blocking unique index so no new operation can race an unresolved op.

CREATE TABLE ledger_ops (
    id                     UUID         PRIMARY KEY,
    payment_id             UUID         NOT NULL REFERENCES payments(id),
    idempotency_key_row_id UUID,
    op_type                VARCHAR(16)  NOT NULL CHECK (op_type IN ('CAPTURE', 'REFUND')),
    status                 VARCHAR(20)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'NEEDS_REVIEW')),
    actor                  VARCHAR(128) NOT NULL,
    reason                 VARCHAR(500) NOT NULL,
    ledger_idempotency_key VARCHAR(128) NOT NULL,
    amount_paise           BIGINT       NOT NULL CHECK (amount_paise > 0),
    fee_paise              BIGINT       NOT NULL CHECK (fee_paise >= 0),
    total_paise            BIGINT       NOT NULL CHECK (total_paise > 0),
    net_to_merchant_paise  BIGINT       NOT NULL CHECK (net_to_merchant_paise >= 0),
    fee_payer              VARCHAR(16)  NOT NULL CHECK (fee_payer IN ('merchant', 'customer')),
    currency               CHAR(3)      NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    clearing_account_id    UUID,
    merchant_account_id    UUID,
    fees_account_id        UUID,
    capture_journal_id     UUID,
    reversal_request_id    UUID,
    ledger_journal_id      UUID,
    retry_count            INT          NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    max_attempts           INT          NOT NULL DEFAULT 10 CHECK (max_attempts >= 1),
    next_attempt_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    locked_by              VARCHAR(128),
    locked_until           TIMESTAMPTZ,
    last_error             VARCHAR(255),
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- At most one active (PENDING) or unresolved (NEEDS_REVIEW) ledger op per payment.
CREATE UNIQUE INDEX uq_ledger_ops_payment_blocking
    ON ledger_ops (payment_id)
    WHERE status IN ('PENDING', 'NEEDS_REVIEW');

CREATE INDEX idx_ledger_ops_pending
    ON ledger_ops (next_attempt_at, created_at, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_ledger_ops_status_created
    ON ledger_ops (status, created_at DESC);

CREATE INDEX idx_ledger_ops_idem_key
    ON ledger_ops (idempotency_key_row_id)
    WHERE idempotency_key_row_id IS NOT NULL;
