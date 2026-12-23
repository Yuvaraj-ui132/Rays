package com.rayspay.payments.api;

import java.time.Instant;
import java.util.UUID;

public record RefundResponse(
        UUID id,
        String status,
        long amountPaise,
        String currency,
        String merchantReference,
        UUID ledgerCaptureJournalId,
        UUID ledgerRefundJournalId,
        Instant updatedAt,
        long totalPaise,
        long feePaise,
        long netToMerchantPaise,
        String feePayer
) {
}
