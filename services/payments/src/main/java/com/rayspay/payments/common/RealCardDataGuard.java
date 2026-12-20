package com.rayspay.payments.common;

import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort test-mode safeguard (not a security control) that rejects strings containing a
 * standalone 13–19 digit Luhn-valid sequence (allowing single spaces or hyphens between digit
 * groups) without echoing or logging the value.
 *
 * <p>Digit runs touching a letter or digit on either side are ignored, and canonical UUID
 * {@code Idempotency-Key} values (8-4-4-4-12 hex digits) are skipped.
 */
public final class RealCardDataGuard {

    private static final Pattern CANDIDATE_PAN =
            Pattern.compile("(?<![\\p{L}\\p{N}])\\d(?:[ -]?\\d){12,18}(?![\\p{L}\\p{N}])");
    private static final Pattern CANONICAL_UUID =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final String ERROR_MESSAGE = "Real card numbers are not permitted in test mode";

    private RealCardDataGuard() {
    }

    public static void assertNoCardData(JsonNode node) {
        if (containsCardData(node)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "REAL_CARD_DATA_REJECTED", ERROR_MESSAGE);
        }
    }

    public static void assertNoCardData(String value) {
        if (containsCardData(value)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "REAL_CARD_DATA_REJECTED", ERROR_MESSAGE);
        }
    }

    /**
     * Checks an {@code Idempotency-Key} value, skipping canonical UUIDs (8-4-4-4-12 hex digits).
     */
    public static void assertNoCardDataForIdempotencyKey(String idempotencyKey) {
        if (isCanonicalUuid(idempotencyKey)) {
            return;
        }
        assertNoCardData(idempotencyKey);
    }

    public static boolean isCanonicalUuid(String value) {
        return value != null && CANONICAL_UUID.matcher(value).matches();
    }

    public static boolean containsCardData(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isString()) {
            return containsCardData(node.asString());
        }
        if (node.isObject()) {
            Iterator<JsonNode> values = node.values().iterator();
            while (values.hasNext()) {
                if (containsCardData(values.next())) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (containsCardData(element)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean containsCardData(String value) {
        if (value == null || value.length() < 13) {
            return false;
        }
        Matcher matcher = CANDIDATE_PAN.matcher(value);
        while (matcher.find()) {
            String candidate = matcher.group();
            String digits = stripSeparators(candidate);
            if (digits.length() >= 13 && digits.length() <= 19 && passesLuhn(digits)) {
                return true;
            }
        }
        return false;
    }

    private static String stripSeparators(String input) {
        StringBuilder sb = new StringBuilder(19);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static boolean passesLuhn(String digits) {
        int sum = 0;
        boolean doubleDigit = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (doubleDigit) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            doubleDigit = !doubleDigit;
        }
        return sum % 10 == 0;
    }
}
