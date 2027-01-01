package com.rays.payments.merchant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "merchant_users")
public class MerchantUserEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false, unique = true)
    private UUID merchantId;

    @Column(name = "email", nullable = false, length = 255)
    private String email;

    @Column(name = "email_norm", nullable = false, unique = true, length = 255)
    private String emailNorm;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected MerchantUserEntity() {
    }

    public MerchantUserEntity(
            UUID merchantId,
            String email,
            String emailNorm,
            String passwordHash,
            Instant createdAt) {
        this.merchantId = merchantId;
        this.email = email;
        this.emailNorm = emailNorm;
        this.passwordHash = passwordHash;
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public String getEmail() {
        return email;
    }

    public String getEmailNorm() {
        return emailNorm;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
