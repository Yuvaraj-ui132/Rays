package com.rayspay.payments.checkout;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface CheckoutSessionRepository extends JpaRepository<CheckoutSessionEntity, UUID> {

    Optional<CheckoutSessionEntity> findByIdAndMerchantId(UUID id, UUID merchantId);

    Optional<CheckoutSessionEntity> findByTokenHash(String tokenHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM CheckoutSessionEntity c WHERE c.tokenHash = :tokenHash")
    Optional<CheckoutSessionEntity> findByTokenHashForUpdate(@Param("tokenHash") String tokenHash);

    Optional<CheckoutSessionEntity> findByPaymentId(UUID paymentId);
}
