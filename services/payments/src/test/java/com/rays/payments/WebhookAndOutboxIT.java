package com.rays.payments;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.webhook.HookmendClient;
import com.rays.payments.webhook.OutboxRelay;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class WebhookAndOutboxIT {

    private static final String TEST_ADMIN_TOKEN = "webhook-it-payments-admin-token-32-chars!!";
    private static final String TEST_HM_ADMIN = "webhook-it-hookmend-admin-token-32-chars!!";
    private static final String TEST_HM_INGEST = "webhook-it-hookmend-ingest-secret-32-bytes";

    private record IngestCall(String slug, String ts, String deliveryId, String signature, String rawBody) {
    }

    private static final Map<String, String> SOURCES_BY_SLUG = new ConcurrentHashMap<>();
    private static final Map<String, String> SOURCE_URLS_BY_ID = new ConcurrentHashMap<>();
    private static final Set<String> SEEN_DELIVERIES = ConcurrentHashMap.newKeySet();
    private static final Set<String> SCHEMAS_BY_SOURCE_AND_TYPE = ConcurrentHashMap.newKeySet();
    private static final List<IngestCall> INGEST_CALLS = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger ADMIN_CALL_COUNT = new AtomicInteger(0);
    private static final AtomicInteger STUB_ADMIN_STATUS = new AtomicInteger(0);
    private static final AtomicInteger STUB_ROTATE_STATUS = new AtomicInteger(0);
    private static volatile Runnable STUB_ON_ROTATE = null;
    private static final AtomicInteger STUB_SCHEMA_STATUS = new AtomicInteger(0);
    private static volatile String STUB_SCHEMA_FAIL_EVENT_TYPE = null;
    private static final AtomicInteger STUB_INGEST_STATUS = new AtomicInteger(200);
    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();

    private static HttpServer stubServer;
    private static String stubBaseUrl;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @BeforeAll
    static void startStub() throws IOException {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/api/sources", WebhookAndOutboxIT::handleAdminSources);
        stubServer.createContext("/api/schemas", WebhookAndOutboxIT::handleAdminSchemas);
        stubServer.createContext("/ingest/", WebhookAndOutboxIT::handleIngest);
        stubServer.setExecutor(Executors.newCachedThreadPool());
        stubServer.start();
        stubBaseUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @BeforeEach
    void resetStub() {
        INGEST_CALLS.clear();
        SEEN_DELIVERIES.clear();
        ADMIN_CALL_COUNT.set(0);
        STUB_ADMIN_STATUS.set(0);
        STUB_ROTATE_STATUS.set(0);
        STUB_ON_ROTATE = null;
        STUB_SCHEMA_STATUS.set(0);
        STUB_SCHEMA_FAIL_EVENT_TYPE = null;
        STUB_INGEST_STATUS.set(200);
    }

    private static void handleAdminSources(HttpExchange ex) throws IOException {
        ADMIN_CALL_COUNT.incrementAndGet();
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + TEST_HM_ADMIN).equals(auth)) {
            sendJson(ex, 401, Map.of("error", "UNAUTHORIZED"));
            return;
        }
        int forced = STUB_ADMIN_STATUS.get();
        if (forced != 0) {
            sendJson(ex, forced, Map.of("error", "FORCED_ERR"));
            return;
        }
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String query = ex.getRequestURI().getQuery();
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        if ("POST".equals(method) && "/api/sources".equals(path)) {
            JsonNode body = STUB_MAPPER.readTree(raw);
            String slug = body.get("slug").asString();
            String url = body.get("downstreamUrl").asString();
            boolean generateOutgoingSecret = body.path("generateOutgoingSecret").asBoolean(false);
            if (SOURCES_BY_SLUG.containsKey(slug)) {
                sendJson(ex, 409, Map.of("error", "SLUG_EXISTS"));
                return;
            }
            String id = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            SOURCES_BY_SLUG.put(slug, id);
            SOURCE_URLS_BY_ID.put(id, url);
            Map<String, Object> resp = new HashMap<>();
            resp.put("_id", id);
            resp.put("slug", slug);
            resp.put("downstreamUrl", url);
            resp.put("active", true);
            resp.put("hasOutgoingSecret", generateOutgoingSecret);
            if (generateOutgoingSecret) {
                resp.put("outgoingSecret", "stub-initial-secret-" + UUID.randomUUID());
            }
            sendJson(ex, 201, resp);
            return;
        }
        if ("POST".equals(method) && path.startsWith("/api/sources/") && path.endsWith("/outgoing-secret/rotate")) {
            Runnable hook = STUB_ON_ROTATE;
            if (hook != null) {
                hook.run();
            }
            int forcedRotate = STUB_ROTATE_STATUS.get();
            if (forcedRotate != 0) {
                sendJson(ex, forcedRotate, Map.of("error", "ROTATE_ERR"));
                return;
            }
            String slug = path.substring("/api/sources/".length(), path.length() - "/outgoing-secret/rotate".length());
            if (!SOURCES_BY_SLUG.containsKey(slug)) {
                sendJson(ex, 404, Map.of("error", "NOT_FOUND"));
                return;
            }
            sendJson(ex, 200, Map.of(
                    "slug", slug,
                    "hasOutgoingSecret", true,
                    "outgoingSecret", "stub-rotated-secret-" + UUID.randomUUID()
            ));
            return;
        }
        if ("GET".equals(method) && "/api/sources".equals(path)) {
            String slug = query != null && query.startsWith("slug=") ? query.substring(5) : null;
            List<Map<String, Object>> out = new ArrayList<>();
            if (slug != null && SOURCES_BY_SLUG.containsKey(slug)) {
                String id = SOURCES_BY_SLUG.get(slug);
                out.add(Map.of("_id", id, "slug", slug, "downstreamUrl", SOURCE_URLS_BY_ID.getOrDefault(id, ""), "active", true));
            }
            sendJson(ex, 200, out);
            return;
        }
        if ("PATCH".equals(method) && path.startsWith("/api/sources/")) {
            String id = path.substring("/api/sources/".length());
            JsonNode body = STUB_MAPPER.readTree(raw);
            String url = body.get("downstreamUrl").asString();
            SOURCE_URLS_BY_ID.put(id, url);
            String slug = SOURCES_BY_SLUG.entrySet().stream()
                    .filter(e -> e.getValue().equals(id)).map(Map.Entry::getKey).findFirst().orElse("unknown");
            sendJson(ex, 200, Map.of("_id", id, "slug", slug, "downstreamUrl", url, "active", true));
            return;
        }
        if ("DELETE".equals(method) && path.startsWith("/api/sources/")) {
            sendJson(ex, 200, Map.of("ok", true));
            return;
        }
        sendJson(ex, 404, Map.of("error", "NOT_FOUND"));
    }

    private static void handleAdminSchemas(HttpExchange ex) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + TEST_HM_ADMIN).equals(auth)) {
            sendJson(ex, 401, Map.of("error", "UNAUTHORIZED"));
            return;
        }
        int forced = STUB_SCHEMA_STATUS.get();
        if (forced != 0) {
            sendJson(ex, forced, Map.of("error", "FORCED_SCHEMA_ERR"));
            return;
        }
        String method = ex.getRequestMethod();
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if ("POST".equals(method)) {
            JsonNode body = STUB_MAPPER.readTree(raw);
            String sourceId = body.get("sourceId").asString();
            String eventType = body.get("eventType").asString();
            String failType = STUB_SCHEMA_FAIL_EVENT_TYPE;
            if (failType != null && failType.equals(eventType)) {
                sendJson(ex, 500, Map.of("error", "PARTIAL_SCHEMA_ERR"));
                return;
            }
            String key = sourceId + ":" + eventType;
            if (!SCHEMAS_BY_SOURCE_AND_TYPE.add(key)) {
                sendJson(ex, 409, Map.of("error", "SCHEMA_EXISTS"));
                return;
            }
            sendJson(ex, 201, Map.of("_id", UUID.randomUUID().toString(), "sourceId", sourceId, "eventType", eventType));
            return;
        }
        sendJson(ex, 404, Map.of("error", "NOT_FOUND"));
    }

    private static void handleIngest(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String slug = path.substring("/ingest/".length());
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String ts = ex.getRequestHeaders().getFirst(HookmendClient.TS_HEADER);
        String delId = ex.getRequestHeaders().getFirst(HookmendClient.DELIVERY_HEADER);
        String sig = ex.getRequestHeaders().getFirst(HookmendClient.SIG_HEADER);
        INGEST_CALLS.add(new IngestCall(slug, ts, delId, sig, raw));

        int status = STUB_INGEST_STATUS.get();
        if (status >= 200 && status < 300) {
            boolean dedup = !SEEN_DELIVERIES.add(slug + ":" + delId);
            sendJson(ex, 200, Map.of("ok", true, "eventId", delId, "deduplicated", dedup));
        } else {
            sendJson(ex, status, Map.of("error", "INGEST_ERR"));
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] bytes = STUB_MAPPER.writeValueAsBytes(obj);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String expectedIngestSig(String ts, String deliveryId, String rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_HM_INGEST.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + deliveryId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(rawBody.getBytes(StandardCharsets.UTF_8));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal());
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> TEST_ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "webhook-it-processor-secret-32-bytes!!!!!!");
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.ledger.jwt-secret", () -> "webhook-it-ledger-jwt-secret-32-bytes!!!!!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.simulator.shared-secret", () -> "webhook-it-simulator-secret-32-bytes!!!!!!");
        registry.add("payments.hookmend.base-url", () -> stubBaseUrl);
        registry.add("payments.hookmend.admin-token", () -> TEST_HM_ADMIN);
        registry.add("payments.hookmend.ingest-secret", () -> TEST_HM_INGEST);
        registry.add("payments.webhooks.allow-insecure", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.outbox-relay.max-attempts", () -> 3);
        registry.add("payments.outbox-relay.backoff-base-ms", () -> 50);
        registry.add("payments.outbox-relay.backoff-max-ms", () -> 200);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OutboxRelay outboxRelay;

    private record MerchantCreds(UUID id, String apiKey) {
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"WH Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(
                UUID.fromString(json.get("merchantId").asString()),
                json.get("apiKey").asString()
        );
    }

    private UUID createPayment(MerchantCreds m, long amount) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "p-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":" + amount + ",\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());
    }

    @Test
    void endpointCrudIdempotencyTenantIsolationAndHookmendUpsert(CapturedOutput output) throws Exception {
        MerchantCreds mA = bootstrapMerchant();
        MerchantCreds mB = bootstrapMerchant();

        // http:// rejected when allow-insecure is false
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "wh-bad-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://example.com/hook\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_WEBHOOK_URL"));

        // Hookmend 500 -> 503 and nothing stored
        STUB_ADMIN_STATUS.set(500);
        String failKey = "wh-down-" + UUID.randomUUID();
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, failKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/hook1\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("WEBHOOK_GATEWAY_UNAVAILABLE"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ?", Integer.class, mA.id())).isZero();
        STUB_ADMIN_STATUS.set(0);

        // Create endpoint (201) + idempotent replay (zero second hookmend call)
        String key1 = "wh-k1-" + UUID.randomUUID();
        MvcResult first = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/hook1\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.hookmendSlug").value("m-" + mA.id()))
                .andExpect(jsonPath("$.active").value(true))
                .andReturn();
        int callsAfterCreate = ADMIN_CALL_COUNT.get();

        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/hook1\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"));
        assertThat(ADMIN_CALL_COUNT.get()).isEqualTo(callsAfterCreate);

        // Same key with different URL -> 422
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/hook2\"}"))
                .andExpect(status().isUnprocessableEntity());

        // Update endpoint with new key -> PATCH existing hookmend source
        MvcResult second = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "wh-k2-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/hook2\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID epId = UUID.fromString(objectMapper.readTree(second.getResponse().getContentAsString()).get("id").asString());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                Integer.class, mA.id())).isEqualTo(1);

        // Tenant isolation: merchant B cannot see or delete merchant A's endpoint
        mockMvc.perform(get("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mB.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(delete("/v1/webhook-endpoints/" + epId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mB.apiKey()))
                .andExpect(status().isNotFound());

        // Merchant A deletes own endpoint
        mockMvc.perform(delete("/v1/webhook-endpoints/" + epId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));

        assertThat(output.getAll())
                .doesNotContain(TEST_HM_ADMIN)
                .doesNotContain(TEST_HM_INGEST)
                .doesNotContain(TEST_ADMIN_TOKEN);
    }

    @Test
    void relaySignsWithMsTimestampNoDotsDedupCrashSafeRetryAndDeadLetter() throws Exception {
        // Clear any leftover pending rows from other tests
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', last_error = 'test_reset' WHERE status = 'PENDING'");

        MerchantCreds mNoEp = bootstrapMerchant();
        MerchantCreds mWithEp = bootstrapMerchant();
        createPayment(mNoEp, 1000L);

        // Row without endpoint -> marked PUBLISHED with last_error='no_endpoint'
        OutboxRelay.RelayStats skipStats = outboxRelay.relayOnce();
        assertThat(skipStats.skipped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT last_error FROM outbox_events WHERE payload->>'merchantId' = ?",
                String.class, mNoEp.id().toString())).isEqualTo("no_endpoint");

        // Register endpoint for mWithEp
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mWithEp.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ep-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/receive\"}"))
                .andExpect(status().isCreated());

        UUID pay1 = createPayment(mWithEp, 5000L);
        OutboxRelay.RelayStats pubStats = outboxRelay.relayOnce();
        assertThat(pubStats.published()).isEqualTo(1);

        assertThat(INGEST_CALLS).hasSize(1);
        IngestCall call = INGEST_CALLS.getFirst();
        assertThat(call.slug()).isEqualTo("m-" + mWithEp.id());
        assertThat(call.ts()).matches("^\\d{13}$"); // epoch milliseconds
        assertThat(call.deliveryId()).doesNotContain(".");
        assertThat(call.signature()).isEqualTo(expectedIngestSig(call.ts(), call.deliveryId(), call.rawBody()));
        JsonNode sentBody = objectMapper.readTree(call.rawBody());
        assertThat(sentBody.get("event").asString()).isEqualTo("payment.created");
        assertThat(sentBody.get("paymentId").asString()).isEqualTo(pay1.toString());
        assertThat(sentBody.get("occurredAt").asString()).isNotBlank();

        // Crash safety: simulate crash after hookmend 200 before local UPDATE commits
        UUID payCrash = createPayment(mWithEp, 6000L);
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION fail_outbox_publish() RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.status = 'PUBLISHED' AND NEW.aggregate_id = '%s'::uuid THEN
                        RAISE EXCEPTION 'simulated crash after 200';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                """.formatted(payCrash));
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_fail_outbox_publish
                BEFORE UPDATE ON outbox_events
                FOR EACH ROW EXECUTE FUNCTION fail_outbox_publish();
                """);
        try {
            try {
                outboxRelay.relayOnce();
            } catch (RuntimeException expected) {
                // rolled back
            }
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS trg_fail_outbox_publish ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS fail_outbox_publish()");
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE aggregate_id = ?", String.class, payCrash)).isEqualTo("PENDING");
        // Active lease prevents immediate reclaim; after lease expires, retry sends exact same deliveryId
        assertThat(outboxRelay.relayOnce().claimed()).isZero();
        jdbcTemplate.update(
                "UPDATE outbox_events SET locked_until = ? WHERE aggregate_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), payCrash);
        OutboxRelay.RelayStats crashRetry = outboxRelay.relayOnce();
        assertThat(crashRetry.published()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE aggregate_id = ?", String.class, payCrash)).isEqualTo("PUBLISHED");

        // Retryable 500 -> backoff -> DEAD_LETTER on attempt 3
        UUID payRetry = createPayment(mWithEp, 7000L);
        STUB_INGEST_STATUS.set(500);
        for (int i = 0; i < 3; i++) {
            jdbcTemplate.update(
                    "UPDATE outbox_events SET next_attempt_at = ? WHERE aggregate_id = ?",
                    Timestamp.from(Instant.now().minusSeconds(1)), payRetry);
            outboxRelay.relayOnce();
        }
        Map<String, Object> deadRow = jdbcTemplate.queryForMap(
                "SELECT status, retry_count FROM outbox_events WHERE aggregate_id = ?", payRetry);
        assertThat(deadRow.get("status")).isEqualTo("DEAD_LETTER");
        assertThat(deadRow.get("retry_count")).isEqualTo(3);

        // Non-retryable 400 -> DEAD_LETTER immediately on attempt 1
        UUID pay400 = createPayment(mWithEp, 8000L);
        STUB_INGEST_STATUS.set(400);
        outboxRelay.relayOnce();
        Map<String, Object> badRow = jdbcTemplate.queryForMap(
                "SELECT status, retry_count FROM outbox_events WHERE aggregate_id = ?", pay400);
        assertThat(badRow.get("status")).isEqualTo("DEAD_LETTER");
        assertThat(badRow.get("retry_count")).isEqualTo(1);
        STUB_INGEST_STATUS.set(200);

        // Parallel relays with FOR UPDATE SKIP LOCKED send each row once
        INGEST_CALLS.clear();
        for (int i = 0; i < 6; i++) {
            createPayment(mWithEp, 1000L + i);
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<OutboxRelay.RelayStats> f1 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return outboxRelay.relayOnce();
        });
        Future<OutboxRelay.RelayStats> f2 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return outboxRelay.relayOnce();
        });
        ready.await();
        go.countDown();
        int totalPublished = f1.get().published() + f2.get().published();
        pool.shutdown();
        assertThat(totalPublished).isEqualTo(6);
        assertThat(INGEST_CALLS).hasSize(6);
    }

    @Test
    void schemasAreProvisionedIdempotentlySurviveFailureAndBackfill(CapturedOutput output) throws Exception {
        SCHEMAS_BY_SOURCE_AND_TYPE.clear();
        MerchantCreds m1 = bootstrapMerchant();
        MerchantCreds m2 = bootstrapMerchant();

        // Register m1 -> all 5 schemas created on Hookmend, schemaStatus='provisioned'
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m1.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "sch-1-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/m1\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.schemaStatus").value("provisioned"))
                .andExpect(jsonPath("$.schemaLastError").value(org.hamcrest.Matchers.nullValue()));
        String src1 = jdbcTemplate.queryForObject(
                "SELECT hookmend_source_id FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                String.class, m1.id());
        assertThat(SCHEMAS_BY_SOURCE_AND_TYPE).hasSize(5);
        assertThat(SCHEMAS_BY_SOURCE_AND_TYPE.stream().filter(k -> k.startsWith(src1 + ":")).count()).isEqualTo(5L);

        // Re-register m1 with new key -> 409 SCHEMA_EXISTS treated as success
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m1.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "sch-1b-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/m1-updated\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.schemaStatus").value("provisioned"))
                .andExpect(jsonPath("$.schemaLastError").value(org.hamcrest.Matchers.nullValue()));

        // Register m2 while /api/schemas returns 500 -> source row MUST still be saved and failure surfaced
        STUB_SCHEMA_STATUS.set(500);
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m2.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "sch-2-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/m2\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.schemaStatus").value("failed"))
                .andExpect(jsonPath("$.schemaLastError").isString());
        Map<String, Object> m2Row = jdbcTemplate.queryForMap(
                "SELECT hookmend_source_id, schema_status, schema_last_error FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                m2.id());
        String src2 = (String) m2Row.get("hookmend_source_id");
        assertThat(src2).isNotBlank();
        assertThat(m2Row.get("schema_status")).isEqualTo("failed");
        assertThat((String) m2Row.get("schema_last_error")).contains("payment.created");
        assertThat(SCHEMAS_BY_SOURCE_AND_TYPE.stream().filter(k -> k.startsWith(src2 + ":")).count()).isZero();

        // Backfill once Hookmend recovers -> m1 schemas count as alreadyExists, m2 schemas created & status updated
        STUB_SCHEMA_STATUS.set(0);
        MvcResult backfillRes = mockMvc.perform(post("/v1/admin/webhooks/backfill-schemas")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode bf = objectMapper.readTree(backfillRes.getResponse().getContentAsString());
        assertThat(bf.get("sourcesProcessed").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(bf.get("created").asInt()).isGreaterThanOrEqualTo(5);
        assertThat(bf.get("alreadyExists").asInt()).isGreaterThanOrEqualTo(5);
        assertThat(bf.get("failed").asInt()).isZero();
        assertThat(SCHEMAS_BY_SOURCE_AND_TYPE.stream().filter(k -> k.startsWith(src1 + ":")).count()).isEqualTo(5L);
        assertThat(SCHEMAS_BY_SOURCE_AND_TYPE.stream().filter(k -> k.startsWith(src2 + ":")).count()).isEqualTo(5L);
        Map<String, Object> m2After = jdbcTemplate.queryForMap(
                "SELECT schema_status, schema_last_error FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                m2.id());
        assertThat(m2After.get("schema_status")).isEqualTo("provisioned");
        assertThat(m2After.get("schema_last_error")).isNull();

        assertThat(output.getAll())
                .doesNotContain(TEST_HM_ADMIN)
                .doesNotContain(TEST_HM_INGEST)
                .doesNotContain(TEST_ADMIN_TOKEN);
    }

    @Test
    void backfillEndpointRequiresAdminTokenAuditsAttemptsAndReportsPartialFailures() throws Exception {
        Integer authFailsBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'admin.auth_failed'", Integer.class);

        // Unauthorized without admin token -> 401 and audit entry written (coalesced until flush)
        mockMvc.perform(post("/v1/admin/webhooks/backfill-schemas"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/v1/admin/audit?limit=1")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN))
                .andExpect(status().isOk());

        Integer authFailsAfter = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'admin.auth_failed'", Integer.class);
        assertThat(authFailsAfter).isEqualTo((authFailsBefore == null ? 0 : authFailsBefore) + 1);

        // Create a merchant whose endpoint fails only on payment.captured
        MerchantCreds m = bootstrapMerchant();
        STUB_SCHEMA_FAIL_EVENT_TYPE = "payment.captured";
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "part-1-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/partial\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.schemaStatus").value("failed"));

        MvcResult backfillRes = mockMvc.perform(post("/v1/admin/webhooks/backfill-schemas")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode bf = objectMapper.readTree(backfillRes.getResponse().getContentAsString());
        assertThat(bf.get("failed").asInt()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT schema_last_error FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                String.class, m.id())).contains("payment.captured");

        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'webhook.schemas_backfilled' AND (details->>'failed')::int = 1",
                Integer.class);
        assertThat(auditCount).isGreaterThanOrEqualTo(1);
        STUB_SCHEMA_FAIL_EVENT_TYPE = null;
    }

    @Test
    void perMerchantSecretReturnedOnceNeverStoredOrLoggedAndRotationIsScopedAndNonTransactional(CapturedOutput output)
            throws Exception {
        MerchantCreds mA = bootstrapMerchant();
        MerchantCreds mB = bootstrapMerchant();
        String idemKey = "sec-reg-" + UUID.randomUUID();

        // 1. First registration returns outgoingSecret once
        MvcResult firstRes = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/merchant-a\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode firstJson = objectMapper.readTree(firstRes.getResponse().getContentAsString());
        String epA = firstJson.get("id").asString();
        String initialSecret = firstJson.get("outgoingSecret").asString();
        assertThat(initialSecret).startsWith("stub-initial-secret-");

        // 2. Replay with same Idempotency-Key returns NO outgoingSecret
        MvcResult replayRes = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/merchant-a\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();
        assertThat(replayRes.getResponse().getContentAsString()).doesNotContain("outgoingSecret").doesNotContain(initialSecret);

        // 3. List endpoint returns NO outgoingSecret
        MvcResult listRes = mockMvc.perform(get("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(listRes.getResponse().getContentAsString()).doesNotContain("outgoingSecret").doesNotContain(initialSecret);

        // 4. Re-registering when Hookmend already has the source (409 path) returns NO secret
        MvcResult reRegRes = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "sec-rereg-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/merchant-a-v2\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode reRegJson = objectMapper.readTree(reRegRes.getResponse().getContentAsString());
        String epA2 = reRegJson.get("id").asString();
        assertThat(reRegRes.getResponse().getContentAsString()).doesNotContain("outgoingSecret");

        // 5. Rotating an inactive endpoint returns 409
        mockMvc.perform(post("/v1/webhook-endpoints/" + epA + "/rotate-secret")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey()))
                .andExpect(status().isConflict());

        // 6. Merchant B cannot rotate Merchant A's endpoint (404)
        mockMvc.perform(post("/v1/webhook-endpoints/" + epA2 + "/rotate-secret")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mB.apiKey()))
                .andExpect(status().isNotFound());

        // 7. Rotate active endpoint outside any open DB transaction (check pg_stat_activity)
        AtomicInteger idleInTxDuringRotate = new AtomicInteger(-1);
        STUB_ON_ROTATE = () -> {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND state = 'idle in transaction'",
                    Integer.class);
            idleInTxDuringRotate.set(count == null ? -1 : count);
        };
        MvcResult rotRes = mockMvc.perform(post("/v1/webhook-endpoints/" + epA2 + "/rotate-secret")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rotJson = objectMapper.readTree(rotRes.getResponse().getContentAsString());
        String rotatedSecret = rotJson.get("outgoingSecret").asString();
        assertThat(rotatedSecret).startsWith("stub-rotated-secret-").isNotEqualTo(initialSecret);
        assertThat(rotJson.get("id").asString()).isEqualTo(epA2);
        assertThat(rotJson.get("hookmendSlug").asString()).isEqualTo("m-" + mA.id());
        assertThat(idleInTxDuringRotate.get()).isZero();

        // 8. Hookmend failure during rotate returns 503
        STUB_ROTATE_STATUS.set(500);
        mockMvc.perform(post("/v1/webhook-endpoints/" + epA2 + "/rotate-secret")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("WEBHOOK_GATEWAY_UNAVAILABLE"));
        STUB_ROTATE_STATUS.set(0);

        // 9. Neither secret appears anywhere in database tables or captured logs
        Integer idemHits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE response_body::text LIKE ? OR response_body::text LIKE ?",
                Integer.class, "%" + initialSecret + "%", "%" + rotatedSecret + "%");
        assertThat(idemHits).isZero();
        Integer epHits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_endpoints WHERE url LIKE ? OR url LIKE ? OR COALESCE(schema_last_error, '') LIKE ? OR COALESCE(schema_last_error, '') LIKE ?",
                Integer.class,
                "%" + initialSecret + "%", "%" + rotatedSecret + "%",
                "%" + initialSecret + "%", "%" + rotatedSecret + "%");
        assertThat(epHits).isZero();
        Integer outboxHits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE payload::text LIKE ? OR payload::text LIKE ?",
                Integer.class, "%" + initialSecret + "%", "%" + rotatedSecret + "%");
        assertThat(outboxHits).isZero();
        assertThat(output.getAll())
                .doesNotContain(initialSecret)
                .doesNotContain(rotatedSecret);
    }
}
