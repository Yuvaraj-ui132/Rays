package com.rayspay.payments.ledger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mints short-lived (60s) HS256 JWTs for calling LedgerGuard with least-privilege identities and roles.
 * Never logs secrets or minted tokens.
 */
@Component
public class LedgerJwtSigner {

    public static final String PAYMENTS_IDENTITY = "rayspay-payments";
    public static final String SANDBOX_APPROVER_IDENTITY = "rayspay-sandbox-approver";
    public static final long DEFAULT_TTL_SECONDS = 60L;

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private final byte[] secretBytes;
    private final String issuer;
    private final ObjectMapper objectMapper;
    private final Clock clock = Clock.systemUTC();

    public LedgerJwtSigner(
            @Value("${payments.ledger.jwt-secret:}") String jwtSecret,
            @Value("${payments.ledger.jwt-issuer:ledgerguard}") String issuer,
            ObjectMapper objectMapper) {
        String trimmed = jwtSecret == null ? "" : jwtSecret.trim();
        byte[] bytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (trimmed.isEmpty() || bytes.length < 32) {
            throw new IllegalStateException(
                    "Fail-closed security error: LEDGER_JWT_SECRET must be at least 32 bytes");
        }
        this.secretBytes = bytes;
        this.issuer = (issuer == null || issuer.isBlank()) ? "ledgerguard" : issuer.trim();
        this.objectMapper = objectMapper;
    }

    public String mintToken(String subject, List<String> roles) {
        return mintToken(subject, roles, DEFAULT_TTL_SECONDS);
    }

    public String mintToken(String subject, List<String> roles, long ttlSeconds) {
        Instant now = Instant.now(clock);
        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", subject);
        claims.put("roles", roles);
        claims.put("iss", issuer);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plusSeconds(ttlSeconds).getEpochSecond());

        String headerSeg = B64_URL.encodeToString(objectMapper.writeValueAsBytes(header));
        String payloadSeg = B64_URL.encodeToString(objectMapper.writeValueAsBytes(claims));
        String signingInput = headerSeg + "." + payloadSeg;
        String sigSeg = B64_URL.encodeToString(hmacSha256(signingInput));
        return signingInput + "." + sigSeg;
    }

    private byte[] hmacSha256(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HS256 signing unavailable", ex);
        }
    }
}
