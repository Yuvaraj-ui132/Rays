package com.rayspay.payments.domain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Enforces allowed payment status transitions (DESIGN.md section 4) and appends audit events atomically.
 */
@Service
public class PaymentStateMachine {

    private static final Logger log = LoggerFactory.getLogger(PaymentStateMachine.class);

    private final PaymentRepository paymentRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final Clock clock = Clock.systemUTC();

    public PaymentStateMachine(
            PaymentRepository paymentRepository,
            PaymentEventRepository paymentEventRepository) {
        this.paymentRepository = paymentRepository;
        this.paymentEventRepository = paymentEventRepository;
    }

    /**
     * Pure transition predicate matching DESIGN.md section 4.
     */
    public static boolean canTransition(PaymentStatus from, PaymentStatus to) {
        if (from == null || to == null || from == to) {
            return false;
        }
        return switch (from) {
            case CREATED -> to == PaymentStatus.AUTHORIZED || to == PaymentStatus.FAILED;
            case AUTHORIZED -> to == PaymentStatus.CAPTURED || to == PaymentStatus.FAILED;
            case CAPTURED -> to == PaymentStatus.REFUNDED;
            case FAILED, REFUNDED -> false;
        };
    }

    @Transactional
    public PaymentEventEntity transition(PaymentEntity payment, PaymentStatus to, String reason) {
        return transition(payment, to, "system", reason);
    }

    @Transactional
    public PaymentEventEntity transition(PaymentEntity payment, PaymentStatus to, String actor, String reason) {
        Objects.requireNonNull(payment, "payment must not be null");
        Objects.requireNonNull(to, "target status must not be null");
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Transition reason must not be blank");
        }
        String normalizedActor = (actor == null || actor.isBlank()) ? "system" : actor.trim();
        String normalizedReason = reason.trim();
        if (normalizedReason.length() > 500) {
            normalizedReason = normalizedReason.substring(0, 500);
        }

        PaymentEntity target = payment.getId() != null
                ? paymentRepository.findByIdForUpdate(payment.getId()).orElse(payment)
                : payment;

        PaymentStatus from = target.getStatus();
        if (!canTransition(from, to)) {
            log.warn("Rejected illegal payment transition paymentId={} from={} to={}", target.getId(), from, to);
            throw new IllegalPaymentTransitionException(from, to);
        }

        Instant now = Instant.now(clock);
        target.setStatus(to);
        target.setUpdatedAt(now);
        if (to == PaymentStatus.FAILED) {
            target.setFailureReason(normalizedReason);
        }
        paymentRepository.save(target);

        if (target != payment) {
            payment.setStatus(to);
            payment.setUpdatedAt(now);
            if (to == PaymentStatus.FAILED) {
                payment.setFailureReason(normalizedReason);
            }
        }

        PaymentEventEntity event = new PaymentEventEntity(
                target.getId(),
                normalizedActor,
                from,
                to,
                normalizedReason,
                now
        );
        return paymentEventRepository.save(event);
    }
}
