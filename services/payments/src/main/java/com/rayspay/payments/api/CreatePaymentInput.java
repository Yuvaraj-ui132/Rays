package com.rayspay.payments.api;

public record CreatePaymentInput(
        long amountPaise,
        String currency,
        String merchantReference
) {
}
