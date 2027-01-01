package com.rays.payments.merchant;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface MerchantUserRepository extends JpaRepository<MerchantUserEntity, UUID> {

    Optional<MerchantUserEntity> findByEmailNorm(String emailNorm);

    Optional<MerchantUserEntity> findByMerchantId(UUID merchantId);

    boolean existsByEmailNorm(String emailNorm);
}
