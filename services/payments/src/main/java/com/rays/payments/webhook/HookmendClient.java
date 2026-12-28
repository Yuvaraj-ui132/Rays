package com.rays.payments.webhook;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.common.SecretValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * REST client for Hookmend {@code v2.0.0} admin API and {@code generic-hmac} ingest endpoint.
 * Signs ingest payloads with {@code HMAC-SHA256(secret, "<timestampMs>.<deliveryId>.<rawBody>")}
 * where timestamp is Unix epoch milliseconds and delivery ID matches {@code ^[A-Za-z0-9_-]{8,128}$}.
 * Never logs admin tokens, ingest secrets, signatures, or response bodies.
 */
@Component
public class HookmendClient {

    public static final String SIG_HEADER = "x-gateway-signature";
    public static final String TS_HEADER = "x-gateway-timestamp";
    public static final String DELIVERY_HEADER = "x-gateway-delivery-id";

    private static final Logger log = LoggerFactory.getLogger(HookmendClient.class);
    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final String baseUrl;
    private final String adminToken;
    private final byte[] ingestSecretBytes;
    private final String sourceSecretEnvVar;
    private final Duration readTimeout;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public HookmendClient(
            PaymentsProperties properties,
            @Value("${payments.hookmend.admin-token:}") String adminToken,
            @Value("${payments.hookmend.ingest-secret:}") String ingestSecret,
            ObjectMapper objectMapper) {
        this(
                properties.getHookmend().getBaseUrl(),
                adminToken,
                ingestSecret,
                properties.getHookmend().getSourceSecretEnvVar(),
                properties.getHookmend().getConnectTimeoutMs(),
                properties.getHookmend().getReadTimeoutMs(),
                objectMapper,
                Clock.systemUTC()
        );
    }

    HookmendClient(
            String baseUrl,
            String adminToken,
            String ingestSecret,
            String sourceSecretEnvVar,
            int connectTimeoutMs,
            int readTimeoutMs,
            ObjectMapper objectMapper,
            Clock clock) {
        String trimmedAdmin = SecretValidator.requireStrongSecret("HOOKMEND_ADMIN_TOKEN", adminToken);
        byte[] ingestBytes = SecretValidator.requireStrongSecretBytes("HOOKMEND_INGEST_SECRET", ingestSecret);
        this.baseUrl = (baseUrl == null ? "http://127.0.0.1:3000" : baseUrl.trim()).replaceAll("/+$", "");
        this.adminToken = trimmedAdmin;
        this.ingestSecretBytes = ingestBytes;
        this.sourceSecretEnvVar = (sourceSecretEnvVar == null || sourceSecretEnvVar.isBlank())
                ? "RAYSPAY_INGEST_SECRET"
                : sourceSecretEnvVar.trim();
        this.readTimeout = Duration.ofMillis(Math.max(100, readTimeoutMs));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(100, connectTimeoutMs)))
                .build();
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * Slug format approved to satisfy Hookmend SLUG_RE (/^[a-z0-9][a-z0-9-]{1,40}$/, max 41 chars).
     * {@code "m-" + UUID} is 38 characters.
     */
    public static String sourceSlugForMerchant(UUID merchantId) {
        return "m-" + merchantId;
    }

    public HookmendSource upsertMerchantSource(UUID merchantId, String downstreamUrl) {
        String slug = sourceSlugForMerchant(merchantId);
        String name = "Merchant " + merchantId;

        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("slug", slug);
        createBody.put("name", name);
        createBody.put("adapter", "generic-hmac");
        createBody.put("secretEnvVar", sourceSecretEnvVar);
        createBody.put("downstreamUrl", downstreamUrl);
        createBody.put("generateOutgoingSecret", true);

        HttpResponse<String> createResp = sendAdmin("POST", "/api/sources", objectMapper.writeValueAsString(createBody));
        if (createResp.statusCode() == 201) {
            return parseSource(createResp.body(), slug, true);
        }
        if (createResp.statusCode() == 409) {
            String existingId = findSourceIdBySlug(slug);
            Map<String, Object> patchBody = new LinkedHashMap<>();
            patchBody.put("name", name);
            patchBody.put("downstreamUrl", downstreamUrl);
            patchBody.put("active", true);
            HttpResponse<String> patchResp = sendAdmin(
                    "PATCH", "/api/sources/" + encodePathSegment(existingId),
                    objectMapper.writeValueAsString(patchBody));
            if (patchResp.statusCode() == 200) {
                return parseSource(patchResp.body(), slug, false);
            }
            log.warn("Hookmend source PATCH failed status={}", patchResp.statusCode());
            throw unavailable();
        }
        log.warn("Hookmend source POST failed status={}", createResp.statusCode());
        throw unavailable();
    }

    /**
     * Rotates the per-source outgoing signing secret on Hookmend via
     * {@code POST /api/sources/{slug}/outgoing-secret/rotate}.
     * Returns the new plaintext secret once; never logs the secret or response body.
     */
    public String rotateOutgoingSecret(String slug) {
        HttpResponse<String> resp = sendAdmin(
                "POST", "/api/sources/" + encodePathSegment(slug) + "/outgoing-secret/rotate", null);
        if (resp.statusCode() != 200) {
            log.warn("Hookmend outgoing secret rotate failed status={}", resp.statusCode());
            throw unavailable();
        }
        try {
            JsonNode json = objectMapper.readTree(resp.body());
            String secret = json.path("outgoingSecret").asString(null);
            if (secret == null || secret.isBlank()) {
                log.warn("Hookmend outgoing secret rotate returned empty secret");
                throw unavailable();
            }
            return secret;
        } catch (RuntimeException ex) {
            throw unavailable();
        }
    }

    public void deactivateSource(String hookmendSourceId) {
        HttpResponse<String> resp = sendAdmin("DELETE", "/api/sources/" + encodePathSegment(hookmendSourceId), null);
        if (resp.statusCode() == 200 || resp.statusCode() == 204 || resp.statusCode() == 404) {
            return;
        }
        log.warn("Hookmend source DELETE failed status={}", resp.statusCode());
        throw unavailable();
    }

    /**
     * Provisions a single JSON Schema (draft-07) on Hookmend via {@code POST /api/schemas}.
     * Treats {@code 409 SCHEMA_EXISTS} as idempotent success. Never throws or logs tokens/bodies.
     */
    public SchemaProvisionResult provisionSchema(String sourceId, String eventType, Map<String, Object> schema) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sourceId", sourceId);
        body.put("eventType", eventType);
        body.put("schema", schema);

        HttpResponse<String> resp;
        try {
            resp = sendAdmin("POST", "/api/schemas", objectMapper.writeValueAsString(body));
        } catch (ApiException ex) {
            return SchemaProvisionResult.FAILED;
        }
        int status = resp.statusCode();
        if (status == 200 || status == 201) {
            return SchemaProvisionResult.CREATED;
        }
        if (status == 409 && isSchemaExistsError(resp.body())) {
            return SchemaProvisionResult.ALREADY_EXISTS;
        }
        log.warn("Hookmend schema POST failed status={} eventType={}", status, eventType);
        return SchemaProvisionResult.FAILED;
    }

    public SchemaProvisionSummary provisionAllSchemas(String sourceId) {
        int created = 0;
        int alreadyExists = 0;
        List<String> failedTypes = new ArrayList<>();
        for (String eventType : PaymentEventSchemas.EVENT_TYPES) {
            SchemaProvisionResult result =
                    provisionSchema(sourceId, eventType, PaymentEventSchemas.buildSchema(eventType));
            switch (result) {
                case CREATED -> created++;
                case ALREADY_EXISTS -> alreadyExists++;
                case FAILED -> failedTypes.add(eventType);
            }
        }
        return new SchemaProvisionSummary(created, alreadyExists, failedTypes.size(), List.copyOf(failedTypes));
    }

    private boolean isSchemaExistsError(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            JsonNode json = objectMapper.readTree(body);
            if (json == null || !json.isObject()) {
                return false;
            }
            return "SCHEMA_EXISTS".equals(json.path("code").asString())
                    || "SCHEMA_EXISTS".equals(json.path("error").asString());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public IngestOutcome ingestEvent(String slug, UUID deliveryId, String rawJsonBody) {
        String deliveryIdStr = deliveryId.toString();
        String timestampMs = String.valueOf(Instant.now(clock).toEpochMilli());
        byte[] rawBytes = rawJsonBody.getBytes(StandardCharsets.UTF_8);
        String signature = "sha256=" + signIngest(timestampMs, deliveryIdStr, rawBytes);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/ingest/" + encodePathSegment(slug)))
                .timeout(readTimeout)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .header(TS_HEADER, timestampMs)
                .header(DELIVERY_HEADER, deliveryIdStr)
                .header(SIG_HEADER, signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBytes))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new IngestOutcome(status, true, false, null);
            }
            boolean retryable = status == 429 || status >= 500;
            return new IngestOutcome(status, false, retryable, "http_" + status);
        } catch (HttpTimeoutException ex) {
            return new IngestOutcome(0, false, true, "timeout");
        } catch (IOException ex) {
            return new IngestOutcome(0, false, true, "io_error");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new IngestOutcome(0, false, true, "interrupted");
        }
    }

    public String signIngest(String timestampMs, String deliveryId, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(ingestSecretBytes, HMAC_ALG));
            mac.update((timestampMs + "." + deliveryId + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HEX.formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private String findSourceIdBySlug(String slug) {
        String encoded = URLEncoder.encode(slug, StandardCharsets.UTF_8);
        HttpResponse<String> resp = sendAdmin("GET", "/api/sources?slug=" + encoded, null);
        if (resp.statusCode() != 200) {
            log.warn("Hookmend source lookup failed status={}", resp.statusCode());
            throw unavailable();
        }
        try {
            JsonNode arr = objectMapper.readTree(resp.body());
            if (arr != null && arr.isArray()) {
                for (JsonNode item : arr) {
                    if (slug.equals(item.path("slug").asString())) {
                        String id = item.path("_id").asString();
                        if (!id.isBlank()) {
                            return id;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Do not log response bodies
        }
        throw unavailable();
    }

    private HookmendSource parseSource(String body, String fallbackSlug, boolean extractSecret) {
        try {
            JsonNode json = objectMapper.readTree(body);
            String id = json.path("_id").asString();
            String slug = json.path("slug").asString(fallbackSlug);
            boolean active = json.path("active").asBoolean(true);
            String outgoingSecret = null;
            if (extractSecret) {
                String candidate = json.path("outgoingSecret").asString(null);
                if (candidate != null && !candidate.isBlank()) {
                    outgoingSecret = candidate;
                }
            }
            if (id == null || id.isBlank()) {
                throw unavailable();
            }
            return new HookmendSource(id, slug, active, outgoingSecret);
        } catch (RuntimeException ex) {
            throw unavailable();
        }
    }

    private HttpResponse<String> sendAdmin(String method, String path, String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(readTimeout)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        if (jsonBody != null) {
            builder.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException ex) {
            log.warn("Hookmend admin request timed out method={} path={}", method, path);
            throw unavailable();
        } catch (IOException ex) {
            log.warn("Hookmend admin request failed due to IO error method={} path={}", method, path);
            throw unavailable();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    static String encodePathSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_GATEWAY_UNAVAILABLE",
                "Webhook gateway unavailable");
    }

    public enum SchemaProvisionResult {
        CREATED,
        ALREADY_EXISTS,
        FAILED
    }

    public record SchemaProvisionSummary(
            int created,
            int alreadyExists,
            int failed,
            List<String> failedEventTypes
    ) {
    }

    public record HookmendSource(String id, String slug, boolean active, String outgoingSecret) {
    }

    public record IngestOutcome(int status, boolean success, boolean retryable, String errorCode) {
    }
}
