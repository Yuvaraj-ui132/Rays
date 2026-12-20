package com.rayspay.payments.common;

/**
 * Standard Rayspay error envelope (DESIGN.md section 5).
 */
public record ApiError(String code, String message, String requestId) {
}
