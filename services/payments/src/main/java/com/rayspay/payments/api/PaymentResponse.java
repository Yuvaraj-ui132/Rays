package com.rayspay.payments.api;

import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(
        UUID id,
        String status,
        long amountPaise,
        String currency,
        String merchantReference,
        Instant createdAt,
        long feePaise,
        long totalPaise,
        long netToMerchantPaise,
        String feePayer
) {
}
