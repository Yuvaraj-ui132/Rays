package com.rayspay.payments.ledger;

/**
 * Integer-only platform fee calculation (2%, rounded half up, in paise).
 */
public final class FeeCalculator {

    private FeeCalculator() {
    }

    public static long calculateFeePaise(long amountPaise) {
        if (amountPaise <= 0) {
            throw new IllegalArgumentException("amountPaise must be positive");
        }
        return Math.addExact(Math.multiplyExact(amountPaise, 2L), 50L) / 100L;
    }
}
