-- Rayspay Payments V5: Hosted checkout sessions, fee_payer, capture_mode, and merchant display/disable fields

ALTER TABLE merchants
    ADD COLUMN display_name VARCHAR(255),
    ADD COLUMN disabled_at  TIMESTAMPTZ;

ALTER TABLE payments
    ADD COLUMN fee_payer          VARCHAR(16) NOT NULL DEFAULT 'merchant' CHECK (fee_payer IN ('merchant', 'customer')),
    ADD COLUMN customer_fee_paise BIGINT      NOT NULL DEFAULT 0 CHECK (customer_fee_paise >= 0),
    ADD COLUMN capture_mode       VARCHAR(16) NOT NULL DEFAULT 'manual' CHECK (capture_mode IN ('manual', 'automatic'));

CREATE TABLE checkout_sessions (
    id               UUID        PRIMARY KEY,
    merchant_id      UUID        NOT NULL REFERENCES merchants(id),
    amount_paise     BIGINT      NOT NULL CHECK (amount_paise > 0),
    currency         CHAR(3)     NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    status           VARCHAR(20) NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'completed', 'expired', 'cancelled')),
    token_hash       CHAR(64)    NOT NULL UNIQUE,
    expires_at       TIMESTAMPTZ NOT NULL,
    payment_id       UUID        UNIQUE REFERENCES payments(id),
    success_url      TEXT,
    cancel_url       TEXT,
    client_reference VARCHAR(64),
    fee_payer        VARCHAR(16) NOT NULL DEFAULT 'merchant' CHECK (fee_payer IN ('merchant', 'customer')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_checkout_sessions_merchant_created
    ON checkout_sessions (merchant_id, created_at DESC);

CREATE INDEX idx_checkout_sessions_open_expires
    ON checkout_sessions (expires_at)
    WHERE status = 'open';
