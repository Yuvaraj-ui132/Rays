package com.rayspay.payments.api;

import java.util.List;

public record PaymentPageResponse(
        List<PaymentResponse> data,
        String nextCursor,
        boolean hasMore
) {
}
