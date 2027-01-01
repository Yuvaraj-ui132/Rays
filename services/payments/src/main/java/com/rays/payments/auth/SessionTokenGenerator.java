package com.rays.payments.auth;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Generates test-mode merchant session tokens ({@code rs_test_<base64url>}) and SHA-256 digests.
 * Only the lookup prefix and SHA-256 hex digest are persisted; plaintext tokens are returned once.
 */
@Component
public class SessionTokenGenerator {

    public static final String TOKEN_TYPE_PREFIX = "rs_test_";
    public static final int RANDOM_BYTE_LENGTH = 32;
    public static final int LOOKUP_PREFIX_LENGTH = 16; // "rs_test_" (8) + 8 base64url chars (48 bits)
    private static final int EXPECTED_TOKEN_LENGTH = TOKEN_TYPE_PREFIX.length() + 43; // 32 bytes base64url unpadded

    private final SecureRandom secureRandom = new SecureRandom();

    public GeneratedSessionToken generate() {
        byte[] randomBytes = new byte[RANDOM_BYTE_LENGTH];
        secureRandom.nextBytes(randomBytes);
        String randomPart = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String fullToken = TOKEN_TYPE_PREFIX + randomPart;
        String tokenPrefix = fullToken.substring(0, LOOKUP_PREFIX_LENGTH);
        String tokenHash = sha256Hex(fullToken);
        return new GeneratedSessionToken(fullToken, tokenPrefix, tokenHash);
    }

    public static boolean hasValidFormat(String rawToken) {
        if (rawToken == null
                || !rawToken.startsWith(TOKEN_TYPE_PREFIX)
                || rawToken.length() != EXPECTED_TOKEN_LENGTH) {
            return false;
        }
        String suffix = rawToken.substring(TOKEN_TYPE_PREFIX.length());
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            boolean valid = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    public static String extractLookupPrefix(String rawToken) {
        if (!hasValidFormat(rawToken)) {
            return null;
        }
        return rawToken.substring(0, LOOKUP_PREFIX_LENGTH);
    }

    public static byte[] sha256Bytes(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String sha256Hex(String value) {
        return HexFormat.of().formatHex(sha256Bytes(value));
    }

    public record GeneratedSessionToken(String plaintextToken, String tokenPrefix, String tokenHash) {
    }
}
