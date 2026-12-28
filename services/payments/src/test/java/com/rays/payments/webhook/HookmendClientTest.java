package com.rays.payments.webhook;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HookmendClientTest {

    // Fixed synthetic vector shared with docs/WEBHOOKS.md
    private static final String VECTOR_SECRET = "synthetic-hookmend-test-secret-0123456789";
    private static final String VECTOR_TIMESTAMP_MS = "1700000000000";
    private static final String VECTOR_DELIVERY_ID = "0b5c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11";
    private static final String VECTOR_BODY = "{\"event\":\"payment.captured\",\"amountPaise\":10000}";
    private static final String VECTOR_EXPECTED_HEX =
            "12ec489d48442d54950f2dc6d0b1fb3e1702c2c08ea3bfdbe854cf6b29e1ab2e";

    @Test
    void signIngestMatchesFixedSyntheticVectorAndStdlibHmac() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(Long.parseLong(VECTOR_TIMESTAMP_MS)), ZoneOffset.UTC);
        HookmendClient client = new HookmendClient(
                "http://127.0.0.1:3000",
                "synthetic-admin-token-0123456789",
                VECTOR_SECRET,
                "RAYSPAY_INGEST_SECRET",
                1000,
                1000,
                new ObjectMapper(),
                fixedClock
        );

        byte[] rawBody = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);
        String actualHex = client.signIngest(VECTOR_TIMESTAMP_MS, VECTOR_DELIVERY_ID, rawBody);

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(VECTOR_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((VECTOR_TIMESTAMP_MS + "." + VECTOR_DELIVERY_ID + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(rawBody);
        String stdlibHex = HexFormat.of().formatHex(mac.doFinal());

        assertThat(actualHex).isEqualTo(stdlibHex);
        assertThat(actualHex).isEqualTo(VECTOR_EXPECTED_HEX);
        assertThat(VECTOR_DELIVERY_ID).matches("^[A-Za-z0-9_-]{8,128}$");
    }

    @Test
    void encodesSpecialCharactersInSourceAndIngestPathSegments() throws Exception {
        assertThat(HookmendClient.encodePathSegment("id/with?special#chars%here"))
                .isEqualTo("id%2Fwith%3Fspecial%23chars%25here");
        assertThat(HookmendClient.encodePathSegment("space here")).isEqualTo("space%20here");

        List<String> capturedRawUris = new ArrayList<>();
        List<String> capturedPostBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            capturedRawUris.add(ex.getRequestURI().toString());
            String path = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            byte[] reqBytes = ex.getRequestBody().readAllBytes();
            byte[] resp;
            int status;
            if ("POST".equals(method) && "/api/sources".equals(path)) {
                capturedPostBodies.add(new String(reqBytes, StandardCharsets.UTF_8));
                status = 409;
                resp = "{\"error\":\"SLUG_EXISTS\"}".getBytes(StandardCharsets.UTF_8);
            } else if ("GET".equals(method) && "/api/sources".equals(path)) {
                status = 200;
                UUID mid = UUID.fromString("11111111-2222-4333-8444-555555555555");
                resp = ("[{\"_id\":\"src/a?b#c%d\",\"slug\":\"m-" + mid + "\",\"active\":true}]")
                        .getBytes(StandardCharsets.UTF_8);
            } else if ("PATCH".equals(method)) {
                status = 200;
                resp = "{\"_id\":\"src/a?b#c%d\",\"slug\":\"m-11111111-2222-4333-8444-555555555555\",\"active\":true}"
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            HookmendClient client = new HookmendClient(
                    baseUrl,
                    "synthetic-admin-token-0123456789",
                    VECTOR_SECRET,
                    "RAYSPAY_INGEST_SECRET",
                    2000,
                    2000,
                    new ObjectMapper(),
                    Clock.systemUTC()
            );
            UUID merchantId = UUID.fromString("11111111-2222-4333-8444-555555555555");
            HookmendClient.HookmendSource src = client.upsertMerchantSource(merchantId, "https://merchant.example/webhook");
            assertThat(src.outgoingSecret()).isNull();
            assertThat(capturedPostBodies).hasSize(1);
            assertThat(capturedPostBodies.getFirst()).contains("\"generateOutgoingSecret\":true");
            client.deactivateSource("src/a?b#c%d");

            assertThat(capturedRawUris).anyMatch(u -> u.equals("/api/sources/src%2Fa%3Fb%23c%25d"));
            assertThat(capturedRawUris.stream().filter(u -> u.equals("/api/sources/src%2Fa%3Fb%23c%25d")).count())
                    .isEqualTo(2L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void paymentEventSchemasUseDraft07CoreRequiredAndAdditionalPropertiesTrue() {
        assertThat(PaymentEventSchemas.EVENT_TYPES).containsExactly(
                "payment.created",
                "payment.authorized",
                "payment.failed",
                "payment.captured",
                "payment.refunded"
        );
        for (String eventType : PaymentEventSchemas.EVENT_TYPES) {
            Map<String, Object> schema = PaymentEventSchemas.buildSchema(eventType);
            assertThat(schema.get("$schema")).isEqualTo("http://json-schema.org/draft-07/schema#");
            assertThat(schema.get("type")).isEqualTo("object");
            assertThat(schema.get("additionalProperties")).isEqualTo(true);
            assertThat(schema.get("required")).isEqualTo(PaymentEventSchemas.CORE_REQUIRED_FIELDS);

            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) schema.get("properties");
            assertThat(props.keySet()).containsAll(PaymentEventSchemas.CORE_REQUIRED_FIELDS);
            String expectedStatus = eventType.substring("payment.".length());
            assertThat(props.get("status")).isEqualTo(Map.of("type", "string", "const", expectedStatus));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> capturedProps =
                (Map<String, Object>) PaymentEventSchemas.buildSchema("payment.captured").get("properties");
        assertThat(capturedProps).containsKeys("ledgerCaptureJournalId", "netPaise");
        @SuppressWarnings("unchecked")
        List<String> capturedRequired =
                (List<String>) PaymentEventSchemas.buildSchema("payment.captured").get("required");
        assertThat(capturedRequired).doesNotContain("ledgerCaptureJournalId", "netPaise");
    }

    @Test
    void provisionAllSchemasHandlesCreatedExistsAndFailureWithoutThrowing() throws Exception {
        AtomicInteger callIdx = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/schemas", ex -> {
            int i = callIdx.incrementAndGet();
            int status;
            String body;
            if (i == 1) {
                status = 201;
                body = "{\"_id\":\"sch1\"}";
            } else if (i == 2) {
                status = 409;
                body = "{\"error\":\"SCHEMA_EXISTS\"}";
            } else if (i == 3) {
                status = 409;
                body = "{\"code\":\"SCHEMA_EXISTS\"}";
            } else if (i == 4) {
                status = 500;
                body = "{\"error\":\"DB_ERR\"}";
            } else {
                status = 201;
                body = "{\"_id\":\"sch5\"}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        try {
            HookmendClient client = new HookmendClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "synthetic-admin-token-0123456789",
                    VECTOR_SECRET,
                    "RAYSPAY_INGEST_SECRET",
                    2000,
                    2000,
                    new ObjectMapper(),
                    Clock.systemUTC()
            );
            HookmendClient.SchemaProvisionSummary summary = client.provisionAllSchemas("src-123");
            assertThat(summary.created()).isEqualTo(2);
            assertThat(summary.alreadyExists()).isEqualTo(2);
            assertThat(summary.failed()).isEqualTo(1);
            assertThat(summary.failedEventTypes()).containsExactly("payment.captured");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void provisionSchemaTreatsNonSchemaExists409AsFailure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/schemas", ex -> {
            byte[] bytes = "{\"error\":\"OTHER_CONFLICT\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(409, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        try {
            HookmendClient client = new HookmendClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "synthetic-admin-token-0123456789",
                    VECTOR_SECRET,
                    "RAYSPAY_INGEST_SECRET",
                    2000,
                    2000,
                    new ObjectMapper(),
                    Clock.systemUTC()
            );
            HookmendClient.SchemaProvisionResult res = client.provisionSchema(
                    "src-123", "payment.created", PaymentEventSchemas.buildSchema("payment.created"));
            assertThat(res).isEqualTo(HookmendClient.SchemaProvisionResult.FAILED);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void ingestEventHandles4014295xxTimeoutAndEncodesSlugPath() throws Exception {
        AtomicInteger statusToReturn = new AtomicInteger(401);
        AtomicInteger sleepMs = new AtomicInteger(0);
        List<String> capturedUris = new ArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ingest/", ex -> {
            capturedUris.add(ex.getRequestURI().toString());
            int delay = sleepMs.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = "{\"ok\":false}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            try {
                ex.sendResponseHeaders(statusToReturn.get(), bytes.length);
                ex.getResponseBody().write(bytes);
            } catch (Exception ignored) {
                // Client may have timed out and closed socket
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            HookmendClient client = new HookmendClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "synthetic-admin-token-0123456789",
                    VECTOR_SECRET,
                    "RAYSPAY_INGEST_SECRET",
                    500,
                    200,
                    new ObjectMapper(),
                    Clock.systemUTC()
            );
            UUID delId = UUID.fromString(VECTOR_DELIVERY_ID);

            statusToReturn.set(401);
            HookmendClient.IngestOutcome r401 = client.ingestEvent("slug/a?b#c%d", delId, VECTOR_BODY);
            assertThat(r401.success()).isFalse();
            assertThat(r401.retryable()).isFalse();
            assertThat(r401.status()).isEqualTo(401);
            assertThat(r401.errorCode()).isEqualTo("http_401");
            assertThat(capturedUris.getFirst()).isEqualTo("/ingest/slug%2Fa%3Fb%23c%25d");

            statusToReturn.set(429);
            HookmendClient.IngestOutcome r429 = client.ingestEvent("m-test", delId, VECTOR_BODY);
            assertThat(r429.success()).isFalse();
            assertThat(r429.retryable()).isTrue();
            assertThat(r429.status()).isEqualTo(429);
            assertThat(r429.errorCode()).isEqualTo("http_429");

            statusToReturn.set(503);
            HookmendClient.IngestOutcome r503 = client.ingestEvent("m-test", delId, VECTOR_BODY);
            assertThat(r503.success()).isFalse();
            assertThat(r503.retryable()).isTrue();
            assertThat(r503.status()).isEqualTo(503);
            assertThat(r503.errorCode()).isEqualTo("http_503");

            sleepMs.set(600);
            statusToReturn.set(200);
            HookmendClient.IngestOutcome rTimeout = client.ingestEvent("m-test", delId, VECTOR_BODY);
            assertThat(rTimeout.success()).isFalse();
            assertThat(rTimeout.retryable()).isTrue();
            assertThat(rTimeout.status()).isZero();
            assertThat(rTimeout.errorCode()).isEqualTo("timeout");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rotateOutgoingSecretReturnsSecretAndMapsFailuresTo503() throws Exception {
        AtomicInteger statusToReturn = new AtomicInteger(200);
        String rotated = "rotated-secret-value-0123456789abcdef012345";
        List<String> capturedPaths = new ArrayList<>();
        AtomicInteger sendEmptySecret = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sources/", ex -> {
            capturedPaths.add(ex.getRequestMethod() + " " + ex.getRequestURI().toString());
            int st = statusToReturn.get();
            String body = st == 200
                    ? (sendEmptySecret.get() == 1
                        ? "{\"slug\":\"m-1\",\"hasOutgoingSecret\":true,\"outgoingSecret\":\"\"}"
                        : "{\"slug\":\"m-1\",\"hasOutgoingSecret\":true,\"outgoingSecret\":\"" + rotated + "\"}")
                    : "{\"error\":\"UPSTREAM_FAIL\"}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(st, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        try {
            HookmendClient client = new HookmendClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "synthetic-admin-token-0123456789",
                    VECTOR_SECRET,
                    "RAYSPAY_INGEST_SECRET",
                    1000,
                    1000,
                    new ObjectMapper(),
                    Clock.systemUTC()
            );

            assertThat(client.rotateOutgoingSecret("m-1")).isEqualTo(rotated);
            assertThat(capturedPaths.getFirst()).isEqualTo("POST /api/sources/m-1/outgoing-secret/rotate");

            statusToReturn.set(500);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.rotateOutgoingSecret("m-1"))
                    .isInstanceOf(com.rays.payments.common.ApiException.class)
                    .extracting("status")
                    .isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);

            statusToReturn.set(200);
            sendEmptySecret.set(1);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.rotateOutgoingSecret("m-1"))
                    .isInstanceOf(com.rays.payments.common.ApiException.class)
                    .extracting("status")
                    .isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            server.stop(0);
        }
    }
}
