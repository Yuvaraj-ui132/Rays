package com.rays.payments.webhook;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.simulator.AuthDispatchWorker;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves that a slow full batch (3 items x 350ms = 1050ms > 600ms lease) renews leases for
 * remaining unstarted items so a second concurrent worker cannot steal them and duplicate calls.
 * Covers OutboxRelay, AuthDispatchWorker, and WebhookSyncReconciler.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class LeaseRenewalSlowBatchIT {

    private static final String ADMIN_TOKEN = "lr-it-admin-token-at-least-32-chars!!!!!!!";
    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();
    private static final AtomicLong STUB_DELAY_MS = new AtomicLong(0L);
    private static final List<String> INGEST_IDS = Collections.synchronizedList(new ArrayList<>());
    private static final List<String> AUTHORIZE_IDS = Collections.synchronizedList(new ArrayList<>());
    private static final List<String> SOURCE_SLUGS = Collections.synchronizedList(new ArrayList<>());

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
        stubServer.createContext("/api/sources", LeaseRenewalSlowBatchIT::handleSources);
        stubServer.createContext("/api/schemas", LeaseRenewalSlowBatchIT::handleSchemas);
        stubServer.createContext("/ingest/", LeaseRenewalSlowBatchIT::handleIngest);
        stubServer.createContext("/v1/authorize", LeaseRenewalSlowBatchIT::handleAuthorize);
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
    void reset() {
        STUB_DELAY_MS.set(0L);
        INGEST_IDS.clear();
        AUTHORIZE_IDS.clear();
        SOURCE_SLUGS.clear();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "lr-it-processor-secret-at-least-32-bytes!!");
        registry.add("payments.checkout.internal-secret", () -> "lr-it-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.ledger.jwt-secret", () -> "lr-it-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.simulator.base-url", () -> stubBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> "lr-it-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.simulator.read-timeout-ms", () -> 2000);
        registry.add("payments.hookmend.base-url", () -> stubBaseUrl);
        registry.add("payments.hookmend.admin-token", () -> "lr-it-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "lr-it-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.hookmend.read-timeout-ms", () -> 2000);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.outbox-relay.batch-size", () -> 3);
        registry.add("payments.outbox-relay.lease-ms", () -> 600);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.webhook-sync.batch-size", () -> 3);
        registry.add("payments.webhook-sync.lease-ms", () -> 600);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.auth-dispatch.batch-size", () -> 3);
        registry.add("payments.auth-dispatch.lease-ms", () -> 600);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.rate-limit.callback-per-minute", () -> 5000);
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

    @Autowired
    private AuthDispatchWorker authDispatchWorker;

    @Autowired
    private WebhookSyncReconciler webhookSyncReconciler;

    @Test
    void outboxTwoWorkersSlowBatchDoesNotStealLeasedRows() throws Exception {
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', last_error = 'reset' WHERE status = 'PENDING'");
        MerchantCreds m = bootstrapMerchant();
        registerEndpoint(m, "https://example.com/lr-outbox");
        for (int i = 0; i < 3; i++) {
            createPayment(m, 1000L + i);
        }

        STUB_DELAY_MS.set(350L); // 3 * 350ms = 1050ms > 600ms lease
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<OutboxRelay.RelayStats> w1 = pool.submit(() -> outboxRelay.relayOnce());
            Thread.sleep(720L); // Past original 600ms lease if renewal were missing
            Future<OutboxRelay.RelayStats> w2 = pool.submit(() -> outboxRelay.relayOnce());

            OutboxRelay.RelayStats s1 = w1.get(10, TimeUnit.SECONDS);
            OutboxRelay.RelayStats s2 = w2.get(10, TimeUnit.SECONDS);
            assertThat(s1.published()).isEqualTo(3);
            assertThat(s2.claimed()).isZero();
            assertThat(INGEST_IDS).hasSize(3).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void authDispatchTwoWorkersSlowBatchDoesNotStealLeasedRows() throws Exception {
        jdbcTemplate.update("UPDATE auth_dispatch_requests SET status = 'DISPATCHED' WHERE status = 'PENDING'");
        MerchantCreds m = bootstrapMerchant();
        Instant past = Instant.now().minusSeconds(1);
        for (int i = 0; i < 3; i++) {
            UUID payId = createPayment(m, 2000L + i);
            jdbcTemplate.update(
                    """
                    INSERT INTO auth_dispatch_requests (
                        payment_id, merchant_id, amount_paise, scenario, request_id,
                        status, retry_count, max_attempts, next_attempt_at, created_at, updated_at
                    )
                    VALUES (?, ?, ?, 'success', ?, 'PENDING', 0, 5, ?, ?, ?)
                    """,
                    payId, m.id(), 2000L + i, UUID.randomUUID().toString(),
                    Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
            );
        }

        STUB_DELAY_MS.set(350L); // 3 * 350ms = 1050ms > 600ms lease
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<AuthDispatchWorker.DispatchStats> w1 = pool.submit(() -> authDispatchWorker.dispatchPendingOnce());
            Thread.sleep(720L); // Past original 600ms lease if renewal were missing
            Future<AuthDispatchWorker.DispatchStats> w2 = pool.submit(() -> authDispatchWorker.dispatchPendingOnce());

            AuthDispatchWorker.DispatchStats s1 = w1.get(10, TimeUnit.SECONDS);
            AuthDispatchWorker.DispatchStats s2 = w2.get(10, TimeUnit.SECONDS);
            assertThat(s1.dispatched()).isEqualTo(3);
            assertThat(s2.claimed()).isZero();
            assertThat(AUTHORIZE_IDS).hasSize(3).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void webhookSyncTwoWorkersSlowBatchDoesNotStealLeasedRows() throws Exception {
        jdbcTemplate.update("UPDATE webhook_sync_ops SET status = 'COMPLETED' WHERE status = 'PENDING'");
        Instant past = Instant.now().minusSeconds(1);
        List<UUID> merchantIds = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            MerchantCreds m = bootstrapMerchant();
            merchantIds.add(m.id());
            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_sync_ops (
                        id, merchant_id, op_type, url, hookmend_slug, sync_version,
                        status, retry_count, next_attempt_at, created_at, updated_at
                    )
                    VALUES (?, ?, 'UPSERT', ?, ?, 1, 'PENDING', 0, ?, ?, ?)
                    """,
                    UUID.randomUUID(), m.id(), "https://example.com/lr-wh-" + i,
                    HookmendClient.sourceSlugForMerchant(m.id()),
                    Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
            );
        }

        STUB_DELAY_MS.set(350L); // 3 * 350ms = 1050ms > 600ms lease
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<WebhookSyncReconciler.ReconcileStats> w1 =
                    pool.submit(() -> webhookSyncReconciler.reconcileOnce());
            Thread.sleep(720L); // Past original 600ms lease if renewal were missing
            Future<WebhookSyncReconciler.ReconcileStats> w2 =
                    pool.submit(() -> webhookSyncReconciler.reconcileOnce());

            WebhookSyncReconciler.ReconcileStats s1 = w1.get(10, TimeUnit.SECONDS);
            WebhookSyncReconciler.ReconcileStats s2 = w2.get(10, TimeUnit.SECONDS);
            assertThat(s1.completed()).isEqualTo(3);
            assertThat(s2.claimed()).isZero();
            assertThat(SOURCE_SLUGS).hasSize(3).doesNotHaveDuplicates();
            for (UUID mId : merchantIds) {
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                        Integer.class, mId)).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"LR Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(UUID.fromString(json.get("merchantId").asString()), json.get("apiKey").asString());
    }

    private UUID createPayment(MerchantCreds m, long amountPaise) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "p-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":" + amountPaise + ",\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());
    }

    private void registerEndpoint(MerchantCreds m, String url) throws Exception {
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ep-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated());
    }

    private static void sleepIfSlow() {
        long ms = STUB_DELAY_MS.get();
        if (ms > 0) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void handleSources(HttpExchange exchange) throws IOException {
        sleepIfSlow();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String slug = STUB_MAPPER.readTree(raw).path("slug").asString("m-stub");
        if (STUB_DELAY_MS.get() > 0) {
            SOURCE_SLUGS.add(slug);
        }
        send(exchange, 201, "{\"_id\":\"src-" + UUID.randomUUID() + "\",\"slug\":\"" + slug + "\",\"active\":true}");
    }

    private static void handleSchemas(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        send(exchange, 201, "{\"ok\":true}");
    }

    private static void handleIngest(HttpExchange exchange) throws IOException {
        sleepIfSlow();
        exchange.getRequestBody().readAllBytes();
        String deliveryId = exchange.getRequestHeaders().getFirst(HookmendClient.DELIVERY_HEADER);
        if (deliveryId != null) {
            INGEST_IDS.add(deliveryId);
        }
        send(exchange, 200, "{\"ok\":true}");
    }

    private static void handleAuthorize(HttpExchange exchange) throws IOException {
        sleepIfSlow();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String paymentId = STUB_MAPPER.readTree(raw).path("paymentId").asString();
        if (paymentId != null && !paymentId.isBlank()) {
            AUTHORIZE_IDS.add(paymentId);
        }
        send(exchange, 202, "{\"result\":\"accepted\"}");
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private record MerchantCreds(UUID id, String apiKey) {
    }
}
