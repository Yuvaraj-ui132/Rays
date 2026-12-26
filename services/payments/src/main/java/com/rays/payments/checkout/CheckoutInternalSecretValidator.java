package com.rays.payments.checkout;

import com.rays.payments.common.SecretValidator;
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
 * Validates {@code CHECKOUT_INTERNAL_SECRET} fail-closed at startup and verifies
 * HMAC-SHA256 signatures over {@code "<timestamp>.<requestId>.<rawBody>"} in constant time.
 */
@Component
public class CheckoutInternalSecretValidator {

    public static final int MIN_SECRET_BYTES = SecretValidator.MIN_SECRET_BYTES;
    public static final long MAX_CLOCK_SKEW_SECONDS = 300L;
    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] secretBytes;
    private final Clock clock;

    @Autowired
    public CheckoutInternalSecretValidator(@Value("${payments.checkout.internal-secret:}") String secret) {
        this(secret, Clock.systemUTC());
    }

    CheckoutInternalSecretValidator(String secret, Clock clock) {
        this.secretBytes = SecretValidator.requireStrongSecretBytes("CHECKOUT_INTERNAL_SECRET", secret);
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

    public boolean verifySignature(String timestamp, String requestId, byte[] rawBody, String presentedSignature) {
        if (timestamp == null || requestId == null || rawBody == null || presentedSignature == null) {
            return false;
        }
        String trimmedSig = presentedSignature.trim();
        if (trimmedSig.isEmpty()) {
            return false;
        }
        byte[] expected = computeHmac(timestamp.trim(), requestId.trim(), rawBody);
        byte[] presented;
        try {
            presented = HEX.parseHex(trimmedSig.toLowerCase());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        return MessageDigest.isEqual(expected, presented);
    }

    public String sign(String timestamp, String requestId, byte[] rawBody) {
        return HEX.formatHex(computeHmac(timestamp, requestId, rawBody));
    }

    private byte[] computeHmac(String timestamp, String requestId, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
            mac.update((timestamp + "." + requestId + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return mac.doFinal();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }
}
