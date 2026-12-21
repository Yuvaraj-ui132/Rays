package com.rayspay.payments.api;

import java.time.Instant;
import java.util.UUID;

public record CaptureResponse(
        UUID id,
        String status,
        long amountPaise,
        long feePaise,
        long netPaise,
        String currency,
        String merchantReference,
        UUID ledgerCaptureJournalId,
        Instant updatedAt,
        long totalPaise,
        long netToMerchantPaise,
        String feePayer
) {
}
