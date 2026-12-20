package com.rayspay.payments.api;

import java.util.UUID;

public record ConfirmResponse(
        UUID paymentId,
        String status,
        String message
) {
}
