package com.rays.payments.auth;

import com.rays.payments.common.SecretValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;

/**
 * Validates {@code PAYMENTS_ADMIN_TOKEN} fail-closed at startup and compares presented tokens in constant time.
 */
@Component
public class AdminTokenValidator {

    public static final int MIN_TOKEN_LENGTH = SecretValidator.MIN_SECRET_BYTES;

    private final byte[] expectedSha256;

    public AdminTokenValidator(@Value("${payments.admin-token:}") String adminToken) {
        String trimmed = SecretValidator.requireStrongSecret("PAYMENTS_ADMIN_TOKEN", adminToken);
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
