-- Rayspay Payments V7: Track Hookmend draft-07 schema provisioning status per webhook endpoint

ALTER TABLE webhook_endpoints
    ADD COLUMN schema_status VARCHAR(16) NOT NULL DEFAULT 'pending'
        CHECK (schema_status IN ('pending', 'provisioned', 'failed')),
    ADD COLUMN schema_last_error VARCHAR(255);
