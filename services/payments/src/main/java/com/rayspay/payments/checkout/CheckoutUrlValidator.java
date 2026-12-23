package com.rayspay.payments.checkout;

import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.RealCardDataGuard;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Validates optional checkout return URLs (success_url, cancel_url).
 * Allows only http/https without embedded credentials (userinfo), max 2048 characters.
 */
public final class CheckoutUrlValidator {

    public static final int MAX_URL_LENGTH = 2048;

    private CheckoutUrlValidator() {
    }

    public static String validateOptionalUrl(String raw, String fieldName) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    fieldName + " exceeds " + MAX_URL_LENGTH + " characters");
        }
        RealCardDataGuard.assertNoCardData(trimmed);

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    fieldName + " must be a valid http or https URL");
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    fieldName + " must use http or https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    fieldName + " must not contain embedded credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    fieldName + " must include a valid host");
        }
        return trimmed;
    }
}
