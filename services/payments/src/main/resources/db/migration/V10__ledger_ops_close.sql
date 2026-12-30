-- Rays V10: Allow admins to close unrecoverable NEEDS_REVIEW ledger_ops with audit metadata.
-- Closing marks the ledger_ops row CLOSED (unblocking uq_ledger_ops_payment_blocking) without
-- calling LedgerGuard or mutating payments.status.

ALTER TABLE ledger_ops
    DROP CONSTRAINT ledger_ops_status_check;

ALTER TABLE ledger_ops
    ADD CONSTRAINT ledger_ops_status_check
    CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'NEEDS_REVIEW', 'CLOSED'));

ALTER TABLE ledger_ops
    ADD COLUMN closed_at    TIMESTAMPTZ,
    ADD COLUMN closed_by    VARCHAR(128),
    ADD COLUMN close_reason VARCHAR(500);
