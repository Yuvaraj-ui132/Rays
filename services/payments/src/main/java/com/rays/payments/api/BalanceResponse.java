package com.rays.payments.api;

import java.time.Instant;

/**
 * Merchant-scoped payable balance response for {@code GET /v1/balances}.
 * Exposes only the calling merchant's liability balance (never global clearing or fee accounts).
 */
public record BalanceResponse(
        long merchantPaise,
        String currency,
        Instant asOf
) {
}
