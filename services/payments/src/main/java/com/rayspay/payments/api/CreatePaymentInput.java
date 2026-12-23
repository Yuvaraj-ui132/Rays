package com.rayspay.payments.api;

public record CreatePaymentInput(
        long amountPaise,
        String currency,
        String merchantReference,
        String feePayer
) {
    public CreatePaymentInput(long amountPaise, String currency, String merchantReference) {
        this(amountPaise, currency, merchantReference, "merchant");
    }

    public CreatePaymentInput {
        if (feePayer == null || feePayer.isBlank()) {
            feePayer = "merchant";
        }
    }
}
