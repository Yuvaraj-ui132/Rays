package com.rayspay.payments.domain;

/**
 * Payment lifecycle states enforced by both the domain state machine and PostgreSQL triggers.
 */
public enum PaymentStatus {
    CREATED("created"),
    AUTHORIZED("authorized"),
    CAPTURED("captured"),
    FAILED("failed"),
    REFUNDED("refunded");

    private final String dbValue;

    PaymentStatus(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }

    public static PaymentStatus fromDbValue(String value) {
        if (value == null) {
            throw new IllegalArgumentException("PaymentStatus value must not be null");
        }
        for (PaymentStatus status : values()) {
            if (status.dbValue.equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown PaymentStatus: " + value);
    }
}
