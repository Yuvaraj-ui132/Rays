package com.rays.payments.checkout;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Generates high-entropy public IDs for reusable payment links ({@code pl_<43 base64url chars>}).
 * Stored directly so merchants can copy the URL again later.
 */
public final class PaymentLinkPublicIdGenerator {

    public static final String PREFIX = "pl_";
    public static final int RANDOM_BYTES = 32;
    public static final Pattern PUBLIC_ID_PATTERN = Pattern.compile("^pl_[A-Za-z0-9_-]{43}$");

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private PaymentLinkPublicIdGenerator() {
    }

    public static String generate() {
        byte[] bytes = new byte[RANDOM_BYTES];
        RANDOM.nextBytes(bytes);
        return PREFIX + BASE64URL.encodeToString(bytes);
    }

    public static boolean isValidFormat(String publicId) {
        return publicId != null && PUBLIC_ID_PATTERN.matcher(publicId).matches();
    }
}
