package com.rayspay.payments.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface PaymentEventRepository extends JpaRepository<PaymentEventEntity, UUID> {

    List<PaymentEventEntity> findByPaymentIdOrderByCreatedAtAsc(UUID paymentId);
}
