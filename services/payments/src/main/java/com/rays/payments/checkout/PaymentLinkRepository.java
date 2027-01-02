package com.rays.payments.checkout;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface PaymentLinkRepository extends JpaRepository<PaymentLinkEntity, UUID> {

    Optional<PaymentLinkEntity> findByIdAndMerchantId(UUID id, UUID merchantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PaymentLinkEntity p WHERE p.id = :id")
    Optional<PaymentLinkEntity> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PaymentLinkEntity p WHERE p.id = :id AND p.merchantId = :merchantId")
    Optional<PaymentLinkEntity> findByIdAndMerchantIdForUpdate(
            @Param("id") UUID id,
            @Param("merchantId") UUID merchantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PaymentLinkEntity p WHERE p.publicId = :publicId")
    Optional<PaymentLinkEntity> findByPublicIdForUpdate(@Param("publicId") String publicId);
}
