package com.rayspay.payments.domain;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentStateMachineTest {

    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED = Map.of(
            PaymentStatus.CREATED, Set.of(PaymentStatus.AUTHORIZED, PaymentStatus.FAILED),
            PaymentStatus.AUTHORIZED, Set.of(PaymentStatus.CAPTURED, PaymentStatus.FAILED),
            PaymentStatus.CAPTURED, Set.of(PaymentStatus.REFUNDED),
            PaymentStatus.FAILED, Set.of(),
            PaymentStatus.REFUNDED, Set.of()
    );

    private PaymentRepository paymentRepository;
    private PaymentEventRepository paymentEventRepository;
    private PaymentStateMachine stateMachine;

    @BeforeEach
    void setUp() {
        paymentRepository = mock(PaymentRepository.class);
        paymentEventRepository = mock(PaymentEventRepository.class);
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(paymentEventRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        stateMachine = new PaymentStateMachine(paymentRepository, paymentEventRepository);
    }

    static Stream<Arguments> allStatePairs() {
        Stream.Builder<Arguments> builder = Stream.builder();
        for (PaymentStatus from : PaymentStatus.values()) {
            for (PaymentStatus to : PaymentStatus.values()) {
                boolean expected = ALLOWED.getOrDefault(from, Set.of()).contains(to);
                builder.add(Arguments.of(from, to, expected));
            }
        }
        return builder.build();
    }

    @ParameterizedTest(name = "canTransition({0} -> {1}) == {2}")
    @MethodSource("allStatePairs")
    void canTransitionMatchesDesignMatrix(PaymentStatus from, PaymentStatus to, boolean expected) {
        assertThat(PaymentStateMachine.canTransition(from, to)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "transition({0} -> {1}) allowed={2}")
    @MethodSource("allStatePairs")
    void transitionEnforcesMatrixAndWritesAuditRow(PaymentStatus from, PaymentStatus to, boolean expected) {
        PaymentEntity payment = new PaymentEntity(
                UUID.randomUUID(),
                "ref-1",
                10_000L,
                "INR",
                from,
                Instant.now()
        );

        if (expected) {
            PaymentEventEntity event = stateMachine.transition(payment, to, "test-actor", "valid transition");
            assertThat(payment.getStatus()).isEqualTo(to);
            assertThat(event.getFromStatus()).isEqualTo(from);
            assertThat(event.getToStatus()).isEqualTo(to);
            assertThat(event.getActor()).isEqualTo("test-actor");
            assertThat(event.getReason()).isEqualTo("valid transition");
            if (to == PaymentStatus.FAILED) {
                assertThat(payment.getFailureReason()).isEqualTo("valid transition");
            }
            verify(paymentRepository).save(payment);
            verify(paymentEventRepository).save(any(PaymentEventEntity.class));
        } else {
            assertThatThrownBy(() -> stateMachine.transition(payment, to, "test-actor", "illegal transition"))
                    .isInstanceOf(IllegalPaymentTransitionException.class)
                    .hasMessageContaining(from.name())
                    .hasMessageContaining(to.name());
            assertThat(payment.getStatus()).isEqualTo(from);
            verify(paymentRepository, never()).save(any());
            verify(paymentEventRepository, never()).save(any());
        }
    }

    @Test
    void nullInputsReturnFalseForCanTransition() {
        assertThat(PaymentStateMachine.canTransition(null, PaymentStatus.CREATED)).isFalse();
        assertThat(PaymentStateMachine.canTransition(PaymentStatus.CREATED, null)).isFalse();
        assertThat(PaymentStateMachine.canTransition(null, null)).isFalse();
    }
}
