-- Rayspay Payments V3: Ledger account mappings and processor event deduplication

CREATE TABLE ledger_accounts (
    purpose           VARCHAR(64)  PRIMARY KEY,
    account_code      VARCHAR(64)  NOT NULL UNIQUE,
    ledger_account_id UUID         NOT NULL UNIQUE,
    account_type      VARCHAR(20)  NOT NULL CHECK (account_type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE', 'EQUITY', 'CLEARING')),
    currency          CHAR(3)      NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

ALTER TABLE merchants
    ADD COLUMN ledger_account_id UUID;

CREATE UNIQUE INDEX uq_merchants_ledger_account_id
    ON merchants (ledger_account_id)
    WHERE ledger_account_id IS NOT NULL;

CREATE TABLE processor_events (
    event_id        UUID         PRIMARY KEY,
    payment_id      UUID         NOT NULL REFERENCES payments(id),
    event_type      VARCHAR(64)  NOT NULL CHECK (event_type IN ('authorization_succeeded', 'authorization_failed')),
    result          VARCHAR(32)  NOT NULL,
    response_status INT          NOT NULL,
    response_body   JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_processor_events_payment_id ON processor_events (payment_id, created_at ASC);
