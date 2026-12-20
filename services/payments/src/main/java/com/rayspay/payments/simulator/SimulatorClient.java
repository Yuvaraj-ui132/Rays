package com.rayspay.payments.simulator;

import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Signed HTTP client for {@code services/simulator} using Java 21 {@link HttpClient}.
 * Signs {@code HMAC-SHA256("<timestamp>.<requestId>.<rawBody>")} with {@code SIMULATOR_SHARED_SECRET}
 * (fail-closed at startup: non-blank, &ge; 32 bytes, not {@code change-me}).
 * Never logs secrets, signatures, or full bodies.
 */
@Component
public class SimulatorClient {

    public static final String TIMESTAMP_HEADER = "X-Rayspay-Timestamp";
    public static final String REQUEST_ID_HEADER = "X-Rayspay-Request-Id";
    public static final String SIGNATURE_HEADER = "X-Rayspay-Signature";
    public static final int MIN_SECRET_BYTES = 32;

    private static final Logger log = LoggerFactory.getLogger(SimulatorClient.class);
    private static final String FORBIDDEN_DEFAULT = "change-me";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final String baseUrl;
    private final byte[] secretBytes;
    private final Duration readTimeout;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public SimulatorClient(
            PaymentsProperties properties,
            @Value("${payments.simulator.shared-secret:}") String sharedSecret,
            ObjectMapper objectMapper) {
        this(
                properties.getSimulator().getBaseUrl(),
                sharedSecret,
                properties.getSimulator().getConnectTimeoutMs(),
                properties.getSimulator().getReadTimeoutMs(),
                objectMapper,
                Clock.systemUTC()
        );
    }

    SimulatorClient(
            String baseUrl,
            String sharedSecret,
            int connectTimeoutMs,
            int readTimeoutMs,
            ObjectMapper objectMapper,
            Clock clock) {
        String trimmed = sharedSecret == null ? "" : sharedSecret.trim();
        byte[] bytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (trimmed.isEmpty()) {
            throw new IllegalStateException(
                    "Fail-closed security error: SIMULATOR_SHARED_SECRET must be set");
        }
        if (FORBIDDEN_DEFAULT.equalsIgnoreCase(trimmed)) {
            throw new IllegalStateException(
                    "Fail-closed security error: SIMULATOR_SHARED_SECRET must not be 'change-me'");
        }
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "Fail-closed security error: SIMULATOR_SHARED_SECRET must be at least "
                            + MIN_SECRET_BYTES + " bytes");
        }
        this.baseUrl = (baseUrl == null ? "http://127.0.0.1:8082" : baseUrl.trim()).replaceAll("/+$", "");
        this.secretBytes = bytes;
        this.readTimeout = Duration.ofMillis(Math.max(100, readTimeoutMs));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(100, connectTimeoutMs)))
                .build();
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public void requestAuthorization(UUID paymentId, long amountPaise, String scenario, String requestId) {
        String safeRequestId = (requestId == null || requestId.isBlank())
                ? UUID.randomUUID().toString()
                : requestId.trim();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("paymentId", paymentId.toString());
        payload.put("amountPaise", amountPaise);
        payload.put("scenario", scenario);
        byte[] rawBody = objectMapper.writeValueAsBytes(payload);

        String timestamp = String.valueOf(Instant.now(clock).getEpochSecond());
        String signature = sign(timestamp, safeRequestId, rawBody);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/authorize"))
                .timeout(readTimeout)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .header(TIMESTAMP_HEADER, timestamp)
                .header(REQUEST_ID_HEADER, safeRequestId)
                .header(SIGNATURE_HEADER, signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException ex) {
            log.warn("Simulator authorize request timed out requestId={}", safeRequestId);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROCESSOR_UNAVAILABLE",
                    "Payment processor timed out");
        } catch (IOException ex) {
            log.warn("Simulator authorize request failed due to IO error requestId={}", safeRequestId);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROCESSOR_UNAVAILABLE",
                    "Payment processor unavailable");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROCESSOR_UNAVAILABLE",
                    "Payment processor request interrupted");
        }

        int status = response.statusCode();
        if (status != 200 && status != 202) {
            log.warn("Simulator authorize returned non-success status={} requestId={}", status, safeRequestId);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROCESSOR_UNAVAILABLE",
                    "Payment processor unavailable");
        }
    }

    public String sign(String timestamp, String requestId, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
            mac.update((timestamp + "." + requestId + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HEX.formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }
}
