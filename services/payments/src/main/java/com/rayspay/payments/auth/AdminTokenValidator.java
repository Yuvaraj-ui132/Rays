package com.rayspay.payments.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;

/**
 * Validates {@code PAYMENTS_ADMIN_TOKEN} fail-closed at startup and compares presented tokens in constant time.
 */
@Component
public class AdminTokenValidator {

    public static final int MIN_TOKEN_LENGTH = 24;
    private static final String FORBIDDEN_DEFAULT = "change-me";

    private final byte[] expectedSha256;

    public AdminTokenValidator(@Value("${payments.admin-token:}") String adminToken) {
        String trimmed = adminToken == null ? "" : adminToken.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalStateException("Fail-closed security error: PAYMENTS_ADMIN_TOKEN must be set");
        }
        if (trimmed.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalStateException(
                    "Fail-closed security error: PAYMENTS_ADMIN_TOKEN must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
        if (FORBIDDEN_DEFAULT.equalsIgnoreCase(trimmed)) {
            throw new IllegalStateException("Fail-closed security error: PAYMENTS_ADMIN_TOKEN must not be 'change-me'");
        }
        this.expectedSha256 = ApiKeyGenerator.sha256Bytes(trimmed);
    }

    public boolean isValid(String presentedToken) {
        if (presentedToken == null || presentedToken.isBlank()) {
            return false;
        }
        byte[] presentedSha256 = ApiKeyGenerator.sha256Bytes(presentedToken.trim());
        return MessageDigest.isEqual(presentedSha256, expectedSha256);
    }
}
