package com.rayspay.payments.api;

import com.rayspay.payments.common.ApiException;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * Opaque keyset pagination cursor encoding {@code (created_at epochMicros, id)}.
 */
public record PaymentCursor(Instant createdAt, UUID id) {

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    public String encode() {
        long epochMicros = Math.addExact(
                Math.multiplyExact(createdAt.getEpochSecond(), 1_000_000L),
                createdAt.getNano() / 1_000L
        );
        String raw = epochMicros + ":" + id;
        return ENCODER.encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static PaymentCursor decode(String token) {
        if (token == null || token.isBlank()) {
            throw invalidCursor();
        }
        try {
            String decoded = new String(DECODER.decode(token), StandardCharsets.UTF_8);
            int sep = decoded.indexOf(':');
            if (sep <= 0 || sep != decoded.lastIndexOf(':')) {
                throw invalidCursor();
            }
            long epochMicros = Long.parseLong(decoded.substring(0, sep));
            long seconds = Math.floorDiv(epochMicros, 1_000_000L);
            long microsRemainder = Math.floorMod(epochMicros, 1_000_000L);
            Instant createdAt = Instant.ofEpochSecond(seconds, microsRemainder * 1_000L);
            UUID id = UUID.fromString(decoded.substring(sep + 1));
            return new PaymentCursor(createdAt, id);
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw invalidCursor();
        }
    }

    private static ApiException invalidCursor() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "Invalid pagination cursor");
    }
}
