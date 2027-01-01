-- Rays V11: Merchant user accounts (bcrypt password hashes) and revocable hashed session tokens.
-- Does not alter existing merchants or api_keys rows; existing API key and admin flows continue unchanged.

CREATE TABLE merchant_users (
    id            UUID         PRIMARY KEY,
    merchant_id   UUID         NOT NULL UNIQUE REFERENCES merchants(id),
    email         VARCHAR(255) NOT NULL,
    email_norm    VARCHAR(255) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_merchant_users_email_norm UNIQUE (email_norm)
);

CREATE TABLE merchant_sessions (
    id           UUID        PRIMARY KEY,
    merchant_id  UUID        NOT NULL REFERENCES merchants(id),
    user_id      UUID        NOT NULL REFERENCES merchant_users(id),
    token_prefix VARCHAR(32) NOT NULL UNIQUE,
    token_hash   CHAR(64)    NOT NULL UNIQUE,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at   TIMESTAMPTZ NOT NULL,
    revoked_at   TIMESTAMPTZ
);

CREATE INDEX idx_merchant_sessions_merchant_id ON merchant_sessions (merchant_id);
CREATE INDEX idx_merchant_sessions_user_id ON merchant_sessions (user_id);
CREATE INDEX idx_merchant_sessions_expires_at ON merchant_sessions (expires_at);
