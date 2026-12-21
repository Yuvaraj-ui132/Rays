package com.rayspay.payments.ledger;

/**
 * Integer-only platform fee calculation (2%, rounded half up, in paise).
 *
 * <p>Rounding rule: {@code fee = (amountPaise * 2 + 50) / 100} using integer division.
 * <ul>
 *   <li>{@code fee_payer = merchant}: customer pays {@code amount}, merchant receives {@code amount - fee}.</li>
 *   <li>{@code fee_payer = customer}: customer pays {@code amount + fee}, merchant receives {@code amount}.</li>
 * </ul>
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

    public static FeeBreakdown calculateBreakdown(long amountPaise, String feePayer) {
        long feePaise = calculateFeePaise(amountPaise);
        if ("customer".equals(feePayer)) {
            long totalPaise = Math.addExact(amountPaise, feePaise);
            return new FeeBreakdown(amountPaise, feePaise, totalPaise, amountPaise, feePaise, "customer");
        }
        long netPaise = amountPaise - feePaise;
        return new FeeBreakdown(amountPaise, feePaise, amountPaise, netPaise, 0L, "merchant");
    }

    public record FeeBreakdown(
            long amountPaise,
            long feePaise,
            long totalPaise,
            long netToMerchantPaise,
            long customerFeePaise,
            String feePayer
    ) {
    }
}
