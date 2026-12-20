package com.rayspay.payments.domain;

/**
 * Thrown when a payment status change violates the allowed state machine transitions.
 */
public class IllegalPaymentTransitionException extends RuntimeException {

    private final PaymentStatus fromStatus;
    private final PaymentStatus toStatus;

    public IllegalPaymentTransitionException(PaymentStatus fromStatus, PaymentStatus toStatus) {
        super("Illegal payment status transition from " + fromStatus + " to " + toStatus);
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
    }

    public PaymentStatus getFromStatus() {
        return fromStatus;
    }

    public PaymentStatus getToStatus() {
        return toStatus;
    }
}
