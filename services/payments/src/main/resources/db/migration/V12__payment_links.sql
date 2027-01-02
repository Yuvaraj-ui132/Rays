-- Rays V12: Reusable payment links backed by checkout_sessions (no second payment path).
-- Purely additive: existing merchants, api_keys, payments, checkout_sessions, merchant_users,
-- and merchant_sessions rows remain unchanged.

CREATE TABLE payment_links (
    id                         UUID         PRIMARY KEY,
    merchant_id                UUID         NOT NULL REFERENCES merchants(id),
    public_id                  VARCHAR(64)  NOT NULL UNIQUE,
    amount_paise               BIGINT       NOT NULL CHECK (amount_paise > 0),
    currency                   CHAR(3)      NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    description                VARCHAR(255) NOT NULL,
    fee_payer                  VARCHAR(16)  NOT NULL DEFAULT 'merchant' CHECK (fee_payer IN ('merchant', 'customer')),
    status                     VARCHAR(20)  NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'paid', 'deactivated')),
    expires_at                 TIMESTAMPTZ  NOT NULL,
    deactivated_at             TIMESTAMPTZ,
    active_checkout_session_id UUID         REFERENCES checkout_sessions(id),
    paid_payment_id            UUID         UNIQUE REFERENCES payments(id),
    created_at                 TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at                 TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_links_merchant_created
    ON payment_links (merchant_id, created_at DESC);

ALTER TABLE checkout_sessions
    ADD COLUMN payment_link_id UUID REFERENCES payment_links(id);

CREATE INDEX idx_checkout_sessions_payment_link
    ON checkout_sessions (payment_link_id)
    WHERE payment_link_id IS NOT NULL;
