package com.rayspay.payments.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payments")
public class PaymentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "merchant_reference", length = 128)
    private String merchantReference;

    @Column(name = "amount_paise", nullable = false, updatable = false)
    private long amountPaise;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, length = 3, updatable = false)
    private String currency;

    @Column(name = "status", nullable = false, length = 20)
    private PaymentStatus status;

    @Column(name = "ledger_capture_journal_id")
    private UUID ledgerCaptureJournalId;

    @Column(name = "ledger_refund_journal_id")
    private UUID ledgerRefundJournalId;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "fee_payer", nullable = false, length = 16, updatable = false)
    private String feePayer = "merchant";

    @Column(name = "customer_fee_paise", nullable = false, updatable = false)
    private long customerFeePaise = 0L;

    @Column(name = "capture_mode", nullable = false, length = 16, updatable = false)
    private String captureMode = "manual";

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentEntity() {
    }

    public PaymentEntity(
            UUID merchantId,
            String merchantReference,
            long amountPaise,
            String currency,
            PaymentStatus status,
            Instant now) {
        this.merchantId = merchantId;
        this.merchantReference = merchantReference;
        this.amountPaise = amountPaise;
        this.currency = currency;
        this.status = status;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public String getMerchantReference() {
        return merchantReference;
    }

    public long getAmountPaise() {
        return amountPaise;
    }

    public String getCurrency() {
        return currency;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public void setStatus(PaymentStatus status) {
        this.status = status;
    }

    public UUID getLedgerCaptureJournalId() {
        return ledgerCaptureJournalId;
    }

    public void setLedgerCaptureJournalId(UUID ledgerCaptureJournalId) {
        this.ledgerCaptureJournalId = ledgerCaptureJournalId;
    }

    public UUID getLedgerRefundJournalId() {
        return ledgerRefundJournalId;
    }

    public void setLedgerRefundJournalId(UUID ledgerRefundJournalId) {
        this.ledgerRefundJournalId = ledgerRefundJournalId;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public String getFeePayer() {
        return feePayer;
    }

    public long getCustomerFeePaise() {
        return customerFeePaise;
    }

    public String getCaptureMode() {
        return captureMode;
    }

    public long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
