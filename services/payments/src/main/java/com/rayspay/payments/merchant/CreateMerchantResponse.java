package com.rayspay.payments.merchant;

import java.time.Instant;
import java.util.UUID;

public record CreateMerchantResponse(
        UUID merchantId,
        String name,
        String apiKey,
        String keyPrefix,
        Instant createdAt
) {
}
