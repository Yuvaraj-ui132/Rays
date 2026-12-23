package com.rayspay.payments.checkout;

import com.rayspay.payments.auth.ApiKeyGenerator;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Generates opaque 32-byte base64url checkout session tokens and computes their SHA-256 hex hashes.
 * Only the hash is stored in the database.
 */
public final class CheckoutTokenGenerator {

    public static final int TOKEN_BYTES = 32;
    public static final Pattern TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private CheckoutTokenGenerator() {
    }

    public static String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return BASE64URL.encodeToString(bytes);
    }

    public static boolean isValidFormat(String token) {
        return token != null && TOKEN_PATTERN.matcher(token).matches();
    }

    public static String hashToken(String token) {
        return ApiKeyGenerator.sha256Hex(token);
    }
}
