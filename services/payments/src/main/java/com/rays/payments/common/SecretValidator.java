package com.rays.payments.common;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Fail-closed startup validator shared by every secret/token check in {@code services/payments}.
 * Rejects blank values, values shorter than 32 UTF-8 bytes, {@code change-me} (any case),
 * values starting with {@code replace_with_} (any case), and values containing
 * {@code example} or {@code placeholder} (any case).
 * Error messages name the variable only — never the secret value.
 */
public final class SecretValidator {

    public static final int MIN_SECRET_BYTES = 32;

    private SecretValidator() {
    }

    public static String requireStrongSecret(String envName, String rawValue) {
        String trimmed = rawValue == null ? "" : rawValue.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalStateException("Fail-closed security error: " + envName + " must be set");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if ("change-me".equals(lower)) {
            throw new IllegalStateException(
                    "Fail-closed security error: " + envName + " must not use a known default value");
        }
        if (lower.startsWith("replace_with_")) {
            throw new IllegalStateException(
                    "Fail-closed security error: " + envName + " must not use a placeholder prefix");
        }
        if (lower.contains("example") || lower.contains("placeholder")) {
            throw new IllegalStateException(
                    "Fail-closed security error: " + envName + " must not contain placeholder text");
        }
        if (trimmed.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "Fail-closed security error: " + envName + " must be at least " + MIN_SECRET_BYTES + " bytes");
        }
        return trimmed;
    }

    public static byte[] requireStrongSecretBytes(String envName, String rawValue) {
        return requireStrongSecret(envName, rawValue).getBytes(StandardCharsets.UTF_8);
    }
}
