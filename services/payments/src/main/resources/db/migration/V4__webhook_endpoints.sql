-- Rayspay Payments V4: Merchant webhook endpoints mapped to hookmend sources

CREATE TABLE webhook_endpoints (
    id                 UUID          PRIMARY KEY,
    merchant_id        UUID          NOT NULL REFERENCES merchants(id),
    url                VARCHAR(2048) NOT NULL,
    hookmend_source_id VARCHAR(64)   NOT NULL,
    hookmend_slug      VARCHAR(41)   NOT NULL,
    active             BOOLEAN       NOT NULL DEFAULT TRUE,
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

-- One active webhook endpoint per merchant in v1
CREATE UNIQUE INDEX uq_webhook_endpoints_merchant_active
    ON webhook_endpoints (merchant_id)
    WHERE active = TRUE;

CREATE UNIQUE INDEX uq_webhook_endpoints_hookmend_slug_active
    ON webhook_endpoints (hookmend_slug)
    WHERE active = TRUE;

CREATE INDEX idx_webhook_endpoints_merchant_id
    ON webhook_endpoints (merchant_id, created_at DESC);
