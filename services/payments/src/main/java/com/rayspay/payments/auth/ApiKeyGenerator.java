package com.rayspay.payments.auth;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Generates test-mode merchant API keys ({@code rk_test_<base64url>}) and SHA-256 digests.
 */
@Component
public class ApiKeyGenerator {

    public static final String KEY_TYPE_PREFIX = "rk_test_";
    public static final int RANDOM_BYTE_LENGTH = 32;
    public static final int LOOKUP_PREFIX_LENGTH = 16; // "rk_test_" (8) + 8 base64url chars (48 bits)
    private static final int MIN_KEY_LENGTH = KEY_TYPE_PREFIX.length() + 43; // 32 bytes base64url unpadded = 43 chars

    private final SecureRandom secureRandom = new SecureRandom();

    public GeneratedApiKey generate() {
        byte[] randomBytes = new byte[RANDOM_BYTE_LENGTH];
        secureRandom.nextBytes(randomBytes);
        String randomPart = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String fullKey = KEY_TYPE_PREFIX + randomPart;
        String keyPrefix = fullKey.substring(0, LOOKUP_PREFIX_LENGTH);
        String keyHash = sha256Hex(fullKey);
        return new GeneratedApiKey(fullKey, keyPrefix, keyHash);
    }

    public static boolean hasValidFormat(String rawKey) {
        if (rawKey == null || !rawKey.startsWith(KEY_TYPE_PREFIX) || rawKey.length() < MIN_KEY_LENGTH) {
            return false;
        }
        String suffix = rawKey.substring(KEY_TYPE_PREFIX.length());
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

    public static String extractLookupPrefix(String rawKey) {
        if (rawKey == null || rawKey.length() < LOOKUP_PREFIX_LENGTH) {
            return null;
        }
        return rawKey.substring(0, LOOKUP_PREFIX_LENGTH);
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

    public record GeneratedApiKey(String plaintextKey, String keyPrefix, String keyHash) {
    }
}
