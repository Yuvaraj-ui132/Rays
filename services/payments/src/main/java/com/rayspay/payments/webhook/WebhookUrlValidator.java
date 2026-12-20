package com.rayspay.payments.webhook;

import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.RealCardDataGuard;
import org.springframework.http.HttpStatus;

import java.net.URI;

/**
 * Validates merchant webhook destination URLs before persistence and hookmend registration.
 */
public final class WebhookUrlValidator {

    public static final int MAX_URL_LENGTH = 2048;

    private WebhookUrlValidator() {
    }

    public static String validate(String rawUrl, boolean allowInsecure) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url is required");
        }
        String trimmed = rawUrl.trim();
        RealCardDataGuard.assertNoCardData(trimmed);

        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must not exceed " + MAX_URL_LENGTH + " characters");
        }

        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url is malformed");
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url must include a scheme");
        }
        String lowerScheme = scheme.toLowerCase();
        if (!"https".equals(lowerScheme) && !(allowInsecure && "http".equals(lowerScheme))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    allowInsecure ? "url must use http or https scheme" : "url must use https scheme");
        }

        if (uri.getRawUserInfo() != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must not contain embedded credentials");
        }
        if (uri.getRawFragment() != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must not contain a fragment");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must include a valid host");
        }

        return trimmed;
    }
}
