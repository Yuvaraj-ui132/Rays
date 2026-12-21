-- Rayspay Payments V6: Append-only, hash-chained admin audit log

CREATE TABLE admin_audit_log (
    id          BIGSERIAL   PRIMARY KEY,
    at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    actor       TEXT        NOT NULL,
    action      TEXT        NOT NULL,
    target_type TEXT        NOT NULL,
    target_id   TEXT,
    details     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    prev_hash   CHAR(64)    NOT NULL,
    row_hash    CHAR(64)    NOT NULL
);

CREATE OR REPLACE FUNCTION prevent_admin_audit_log_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'admin_audit_log is append-only; % operations are forbidden', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_prevent_admin_audit_log_update_delete
    BEFORE UPDATE OR DELETE ON admin_audit_log
    FOR EACH ROW
    EXECUTE FUNCTION prevent_admin_audit_log_mutation();

CREATE TRIGGER trg_prevent_admin_audit_log_truncate
    BEFORE TRUNCATE ON admin_audit_log
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_admin_audit_log_mutation();
