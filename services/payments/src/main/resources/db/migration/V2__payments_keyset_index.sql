-- Keyset pagination indexes for GET /v1/payments
CREATE INDEX IF NOT EXISTS idx_payments_merchant_created_id
    ON payments (merchant_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_payments_merchant_status_created_id
    ON payments (merchant_id, status, created_at DESC, id DESC);
