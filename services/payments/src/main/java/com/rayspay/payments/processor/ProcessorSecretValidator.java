package com.rayspay.payments.processor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Validates {@code PAYMENTS_PROCESSOR_SECRET} fail-closed at startup and verifies
 * HMAC-SHA256 signatures over {@code "<timestamp>.<eventId>.<rawBody>"} in constant time.
 * Never logs secrets or signatures.
 */
@Component
public class ProcessorSecretValidator {

    public static final int MIN_SECRET_BYTES = 32;
    public static final long MAX_CLOCK_SKEW_SECONDS = 300L;
    private static final String FORBIDDEN_DEFAULT = "change-me";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] secretBytes;
    private final Clock clock;

    @Autowired
    public ProcessorSecretValidator(@Value("${payments.processor-secret:}") String secret) {
        this(secret, Clock.systemUTC());
    }

    ProcessorSecretValidator(String secret, Clock clock) {
        String trimmed = secret == null ? "" : secret.trim();
        byte[] bytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (trimmed.isEmpty()) {
            throw new IllegalStateException("Fail-closed security error: PAYMENTS_PROCESSOR_SECRET must be set");
        }
        if (FORBIDDEN_DEFAULT.equalsIgnoreCase(trimmed)) {
            throw new IllegalStateException(
                    "Fail-closed security error: PAYMENTS_PROCESSOR_SECRET must not be 'change-me'");
        }
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "Fail-closed security error: PAYMENTS_PROCESSOR_SECRET must be at least "
                            + MIN_SECRET_BYTES + " bytes");
        }
        this.secretBytes = bytes;
        this.clock = clock;
    }

    public boolean isTimestampFresh(String timestampHeader) {
        if (timestampHeader == null || timestampHeader.isBlank()) {
            return false;
        }
        try {
            long tsEpoch = Long.parseLong(timestampHeader.trim());
            long nowEpoch = Instant.now(clock).getEpochSecond();
            return Math.abs(nowEpoch - tsEpoch) <= MAX_CLOCK_SKEW_SECONDS;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    public boolean verifySignature(String timestamp, String eventId, byte[] rawBody, String presentedSignature) {
        if (timestamp == null || eventId == null || rawBody == null || presentedSignature == null) {
            return false;
        }
        String trimmedSig = presentedSignature.trim();
        if (trimmedSig.isEmpty()) {
            return false;
        }
        byte[] expected = computeHmac(timestamp.trim(), eventId.trim(), rawBody);
        byte[] presented;
        try {
            presented = HEX.parseHex(trimmedSig.toLowerCase());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        return MessageDigest.isEqual(expected, presented);
    }

    String sign(String timestamp, String eventId, byte[] rawBody) {
        return HEX.formatHex(computeHmac(timestamp, eventId, rawBody));
    }

    private byte[] computeHmac(String timestamp, String eventId, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
            byte[] prefix = (timestamp + "." + eventId + ".").getBytes(StandardCharsets.UTF_8);
            mac.update(prefix);
            mac.update(rawBody);
            return mac.doFinal();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }
}
