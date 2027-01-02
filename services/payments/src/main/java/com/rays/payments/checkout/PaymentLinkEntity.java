package com.rays.payments.checkout;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_links")
public class PaymentLinkEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "public_id", nullable = false, length = 64, unique = true, updatable = false)
    private String publicId;

    @Column(name = "amount_paise", nullable = false, updatable = false)
    private long amountPaise;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, length = 3, updatable = false)
    private String currency;

    @Column(name = "description", nullable = false, length = 255, updatable = false)
    private String description;

    @Column(name = "fee_payer", nullable = false, length = 16, updatable = false)
    private String feePayer;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "deactivated_at")
    private Instant deactivatedAt;

    @Column(name = "active_checkout_session_id")
    private UUID activeCheckoutSessionId;

    @Column(name = "paid_payment_id", unique = true)
    private UUID paidPaymentId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentLinkEntity() {
    }

    public PaymentLinkEntity(
            UUID merchantId,
            String publicId,
            long amountPaise,
            String currency,
            String description,
            String feePayer,
            Instant expiresAt,
            Instant now) {
        this.merchantId = merchantId;
        this.publicId = publicId;
        this.amountPaise = amountPaise;
        this.currency = currency;
        this.description = description;
        this.feePayer = feePayer;
        this.status = "active";
        this.expiresAt = expiresAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public String getPublicId() {
        return publicId;
    }

    public long getAmountPaise() {
        return amountPaise;
    }

    public String getCurrency() {
        return currency;
    }

    public String getDescription() {
        return description;
    }

    public String getFeePayer() {
        return feePayer;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getDeactivatedAt() {
        return deactivatedAt;
    }

    public void setDeactivatedAt(Instant deactivatedAt) {
        this.deactivatedAt = deactivatedAt;
    }

    public UUID getActiveCheckoutSessionId() {
        return activeCheckoutSessionId;
    }

    public void setActiveCheckoutSessionId(UUID activeCheckoutSessionId) {
        this.activeCheckoutSessionId = activeCheckoutSessionId;
    }

    public UUID getPaidPaymentId() {
        return paidPaymentId;
    }

    public void setPaidPaymentId(UUID paidPaymentId) {
        this.paidPaymentId = paidPaymentId;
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
