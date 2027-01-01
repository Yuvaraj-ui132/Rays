package com.rays.payments.merchant;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface MerchantSessionRepository extends JpaRepository<MerchantSessionEntity, UUID> {

    Optional<MerchantSessionEntity> findByTokenPrefix(String tokenPrefix);
}
