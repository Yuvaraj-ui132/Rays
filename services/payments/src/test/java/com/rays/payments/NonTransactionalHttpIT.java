package com.rays.payments.webhook;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.simulator.AuthDispatchWorker;
import com.rays.payments.simulator.SimulatorClient;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Concurrency, timeout, lease-fencing, and crash-recovery tests for:
 * <ul>
 *   <li>{@link OutboxRelay} lease claim/send/conditional update</li>
 *   <li>{@link WebhookEndpointService} + {@link WebhookSyncReconciler}</li>
 *   <li>Confirm dispatch + {@link AuthDispatchWorker} + double-authorization protection</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class NonTransactionalHttpIT {

    private static final String ADMIN_TOKEN = "ntx-it-admin-token-at-least-32-chars!!!!!!";
    private static final String PROC_SECRET = "ntx-it-processor-secret-at-least-32-bytes!";
    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();

    private static final AtomicLong HOOKMEND_DELAY_MS = new AtomicLong(0L);
    private static final AtomicLong SIM_DELAY_MS = new AtomicLong(0L);
    private static final AtomicInteger HOOKMEND_SOURCE_STATUS = new AtomicInteger(0);
    private static final AtomicInteger HOOKMEND_INGEST_STATUS = new AtomicInteger(200);
    private static final AtomicInteger SIM_STATUS = new AtomicInteger(202);
    private static final Map<String, String> SOURCES_BY_SLUG = new ConcurrentHashMap<>();
    private static final Map<String, String> SOURCE_URLS_BY_ID = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> SOURCE_ACTIVE_BY_ID = new ConcurrentHashMap<>();
    private static final List<String> INGEST_DELIVERY_IDS = Collections.synchronizedList(new ArrayList<>());
    private static final List<String> SIM_REQUEST_IDS = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicReference<String> LAST_UPSERT_URL = new AtomicReference<>();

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
        stubServer.createContext("/api/sources", NonTransactionalHttpIT::handleSources);
        stubServer.createContext("/api/schemas", NonTransactionalHttpIT::handleSchemas);
        stubServer.createContext("/ingest/", NonTransactionalHttpIT::handleIngest);
        stubServer.createContext("/v1/authorize", NonTransactionalHttpIT::handleAuthorize);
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
        HOOKMEND_DELAY_MS.set(0L);
        SIM_DELAY_MS.set(0L);
        HOOKMEND_SOURCE_STATUS.set(0);
        HOOKMEND_INGEST_STATUS.set(200);
        SIM_STATUS.set(202);
        INGEST_DELIVERY_IDS.clear();
        SIM_REQUEST_IDS.clear();
        LAST_UPSERT_URL.set(null);
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> PROC_SECRET);
        registry.add("payments.checkout.internal-secret", () -> "ntx-it-checkout-secret-at-least-32-bytes!!");
        registry.add("payments.ledger.jwt-secret", () -> "ntx-it-ledger-jwt-secret-at-least-32-bytes");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.simulator.base-url", () -> stubBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> "ntx-it-simulator-secret-at-least-32-bytes!");
        registry.add("payments.simulator.read-timeout-ms", () -> 400);
        registry.add("payments.hookmend.base-url", () -> stubBaseUrl);
        registry.add("payments.hookmend.admin-token", () -> "ntx-it-hookmend-admin-at-least-32-chars!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "ntx-it-hookmend-ingest-at-least-32-bytes!!");
        registry.add("payments.hookmend.read-timeout-ms", () -> 400);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.outbox-relay.lease-ms", () -> 2000);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.webhook-sync.lease-ms", () -> 2000);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.auth-dispatch.lease-ms", () -> 2000);
        registry.add("payments.auth-dispatch.max-attempts", () -> 2);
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
    private WebhookSyncReconciler webhookSyncReconciler;

    @Autowired
    private AuthDispatchWorker authDispatchWorker;

    @Test
    void outboxLeaseFencingPreventsOldOwnerFromOverwritingNewerResultAndHandlesTimeout() throws Exception {
        // Isolate pending rows
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', last_error = 'reset' WHERE status = 'PENDING'");
        MerchantCreds m = bootstrapMerchant();
        registerEndpoint(m, "https://example.com/ntx-outbox");
        UUID paymentId = createPayment(m, 1500L);
        UUID eventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE aggregate_id = ?", UUID.class, paymentId);

        // 1) Old owner claims row
        Instant now = Instant.now();
        OutboxRelay.ClaimBatch claimA = outboxRelay.claimBatch("owner-A", now, now.plusSeconds(2));
        assertThat(claimA.rows()).hasSize(1);
        assertThat(claimA.rows().getFirst().id()).isEqualTo(eventId);

        // Active lease protects row from owner-B
        OutboxRelay.ClaimBatch claimBTooEarly = outboxRelay.claimBatch("owner-B", now.plusMillis(500), now.plusSeconds(5));
        assertThat(claimBTooEarly.rows()).isEmpty();

        // Simulate lease expiry -> owner-B reclaims and finishes PUBLISHED
        jdbcTemplate.update(
                "UPDATE outbox_events SET locked_until = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(1)), eventId);
        OutboxRelay.ClaimBatch claimB = outboxRelay.claimBatch("owner-B", now, now.plusSeconds(5));
        assertThat(claimB.rows()).hasSize(1);
        assertThat(outboxRelay.markPublishedIfOwned(eventId, "owner-B")).isTrue();

        // Late owner-A tries to overwrite with retry / dead-letter / published -> MUST be fenced out
        assertThat(outboxRelay.markRetryIfOwned(eventId, "owner-A", 5, now.plusSeconds(60), "stale")).isFalse();
        assertThat(outboxRelay.markDeadLetterIfOwned(eventId, "owner-A", 9, "stale")).isFalse();
        assertThat(outboxRelay.markPublishedIfOwned(eventId, "owner-A")).isFalse();
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, last_error FROM outbox_events WHERE id = ?", eventId);
        assertThat(row.get("status")).isEqualTo("PUBLISHED");
        assertThat(row.get("retry_count")).isEqualTo(0);
        assertThat(row.get("last_error")).isNull();

        // 2) Timeout handling + same deliveryId on retry
        UUID payTimeout = createPayment(m, 2500L);
        UUID timeoutEventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE aggregate_id = ?", UUID.class, payTimeout);
        HOOKMEND_DELAY_MS.set(900L); // > 400ms read timeout
        OutboxRelay.RelayStats timeoutStats = outboxRelay.relayOnce();
        assertThat(timeoutStats.retried()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT last_error FROM outbox_events WHERE id = ?", String.class, timeoutEventId)).isEqualTo("timeout");

        // Recover Hookmend, make row due -> retries with EXACT same deliveryId and publishes
        HOOKMEND_DELAY_MS.set(0L);
        jdbcTemplate.update(
                "UPDATE outbox_events SET next_attempt_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), timeoutEventId);
        OutboxRelay.RelayStats retryStats = outboxRelay.relayOnce();
        assertThat(retryStats.published()).isEqualTo(1);
        assertThat(INGEST_DELIVERY_IDS).contains(timeoutEventId.toString());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE id = ?", String.class, timeoutEventId)).isEqualTo("PUBLISHED");
    }

    @Test
    void webhookConcurrentRegisterCrashRecoveryAndDeleteReconciliationWork() throws Exception {
        // 1) Concurrent registrations for same merchant -> exactly 1 active row
        MerchantCreds m1 = bootstrapMerchant();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(post("/v1/webhook-endpoints")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + m1.apiKey())
                                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "conc-1-" + UUID.randomUUID())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"url\":\"https://example.com/conc-a\"}"))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(post("/v1/webhook-endpoints")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + m1.apiKey())
                                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "conc-2-" + UUID.randomUUID())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"url\":\"https://example.com/conc-b\"}"))
                        .andReturn().getResponse().getStatus();
            });
            ready.await();
            go.countDown();
            assertThat(f1.get()).isEqualTo(201);
            assertThat(f2.get()).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                Integer.class, m1.id())).isEqualTo(1);
        webhookSyncReconciler.reconcileOnce();

        // 2) Crash recovery between Hookmend upsert and DB commit
        MerchantCreds mCrash = bootstrapMerchant();
        String crashSlug = HookmendClient.sourceSlugForMerchant(mCrash.id());
        jdbcTemplate.update(
                """
                INSERT INTO webhook_sync_ops (
                    id, merchant_id, op_type, url, hookmend_slug, sync_version,
                    status, retry_count, next_attempt_at, locked_by, locked_until, created_at, updated_at
                )
                VALUES (?, ?, 'UPSERT', 'https://example.com/recovered', ?, 1,
                        'PENDING', 0, ?, 'dead-worker', ?, ?, ?)
                """,
                UUID.randomUUID(), mCrash.id(), crashSlug,
                Timestamp.from(Instant.now().minusSeconds(5)),
                Timestamp.from(Instant.now().minusSeconds(2)),
                Timestamp.from(Instant.now().minusSeconds(5)),
                Timestamp.from(Instant.now().minusSeconds(5))
        );
        WebhookSyncReconciler.ReconcileStats recStats = webhookSyncReconciler.reconcileOnce();
        assertThat(recStats.completed()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT url FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                String.class, mCrash.id())).isEqualTo("https://example.com/recovered");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT schema_status FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                String.class, mCrash.id())).isEqualTo("provisioned");

        // 3) Delete while Hookmend returns 500 -> DB marks inactive immediately; reconciler completes deactivation
        String epId = jdbcTemplate.queryForObject(
                "SELECT id::text FROM webhook_endpoints WHERE merchant_id = ? AND active = TRUE",
                String.class, mCrash.id());
        String sourceId = jdbcTemplate.queryForObject(
                "SELECT hookmend_source_id FROM webhook_endpoints WHERE id = ?::uuid",
                String.class, epId);
        HOOKMEND_SOURCE_STATUS.set(500);
        mockMvc.perform(delete("/v1/webhook-endpoints/" + epId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mCrash.apiKey()))
                .andExpect(status().isServiceUnavailable());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT active FROM webhook_endpoints WHERE id = ?::uuid", Boolean.class, epId)).isFalse();
        assertThat(SOURCE_ACTIVE_BY_ID.getOrDefault(sourceId, true)).isTrue();

        HOOKMEND_SOURCE_STATUS.set(0);
        jdbcTemplate.update(
                "UPDATE webhook_sync_ops SET next_attempt_at = ? WHERE merchant_id = ? AND op_type = 'DELETE' AND status = 'PENDING'",
                Timestamp.from(Instant.now().minusSeconds(1)), mCrash.id());
        webhookSyncReconciler.reconcileOnce();
        assertThat(SOURCE_ACTIVE_BY_ID.get(sourceId)).isFalse();
    }

    @Test
    void confirmTimeoutRetriesAutomaticallyExhaustsToFailedAndNeverDoubleAuthorizes() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID payTimeout = createPayment(m, 3000L);
        String idemKey = "sim-to-" + UUID.randomUUID();

        // 1) Simulator times out (900ms > 400ms read timeout) -> 503 + idempotency key deleted + durable row kept
        SIM_DELAY_MS.set(900L);
        mockMvc.perform(post("/v1/payments/" + payTimeout + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_PROCESSOR_UNAVAILABLE"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE merchant_id = ? AND key = ?",
                Integer.class, m.id(), idemKey)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM auth_dispatch_requests WHERE payment_id = ?",
                String.class, payTimeout)).isEqualTo("PENDING");

        // Recover simulator -> background worker retries automatically with same requestId
        SIM_DELAY_MS.set(0L);
        jdbcTemplate.update(
                "UPDATE auth_dispatch_requests SET next_attempt_at = ? WHERE payment_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), payTimeout);
        AuthDispatchWorker.DispatchStats disp = authDispatchWorker.dispatchPendingOnce();
        assertThat(disp.dispatched()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM auth_dispatch_requests WHERE payment_id = ?",
                String.class, payTimeout)).isEqualTo("DISPATCHED");

        // 2) Duplicate / late authorization callbacks never authorize twice
        String firstBody = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + payTimeout
                + "\",\"type\":\"authorization_succeeded\"}";
        assertThat(signedProcessorCallback(firstBody)).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, payTimeout)).isEqualTo("authorized");

        String secondBody = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + payTimeout
                + "\",\"type\":\"authorization_succeeded\"}";
        assertThat(signedProcessorCallback(secondBody)).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE payment_id = ? AND to_status = 'authorized'",
                Integer.class, payTimeout)).isEqualTo(1);

        // 3) Max dispatch attempts exhausted -> payment transitions created -> failed (never stuck forever)
        UUID payExhaust = createPayment(m, 4000L);
        SIM_STATUS.set(500);
        mockMvc.perform(post("/v1/payments/" + payExhaust + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "exh-" + UUID.randomUUID()))
                .andExpect(status().isServiceUnavailable());
        jdbcTemplate.update(
                "UPDATE auth_dispatch_requests SET next_attempt_at = ? WHERE payment_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), payExhaust);
        AuthDispatchWorker.DispatchStats exh = authDispatchWorker.dispatchPendingOnce();
        assertThat(exh.deadLetter()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM auth_dispatch_requests WHERE payment_id = ?",
                String.class, payExhaust)).isEqualTo("DEAD_LETTER");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, payExhaust)).isEqualTo("failed");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.failed'",
                Integer.class, payExhaust)).isEqualTo(1);

        // Late callback after dispatch-exhausted failure is safely ignored
        String lateBody = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + payExhaust
                + "\",\"type\":\"authorization_succeeded\"}";
        assertThat(signedProcessorCallback(lateBody)).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, payExhaust)).isEqualTo("failed");
    }

    @Test
    void confirmIdempotencyCrashWindowResumesSameHashAndRejectsDifferentHash() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID payId = createPayment(m, 5500L);
        String idemKey = "crash-c-" + UUID.randomUUID();
        String sameHash = sha256Json("{\"method\":\"POST\",\"path\":\"/v1/payments/" + payId
                + "/confirm\",\"testScenario\":\"success\"}");
        UUID idemId = UUID.randomUUID();
        Instant now = Instant.now();

        // Simulate crash after TX1 reserved idempotency_keys (response_status NULL, active in-progress lease)
        jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                idemId, m.id(), idemKey, sameHash,
                Timestamp.from(now.plusSeconds(60)), Timestamp.from(now), Timestamp.from(now.plusSeconds(86400))
        );

        // Active lease: different hash -> 422, same hash -> 409 IDEMPOTENCY_IN_PROGRESS
        mockMvc.perform(post("/v1/payments/" + payId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"insufficient_funds\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mockMvc.perform(post("/v1/payments/" + payId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"success\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_IN_PROGRESS"));

        // Lease expires after crash: different hash STILL rejected 422; same hash resumes safely -> 202
        jdbcTemplate.update("UPDATE idempotency_keys SET in_progress_until = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(2)), idemId);
        mockMvc.perform(post("/v1/payments/" + payId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"insufficient_funds\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mockMvc.perform(post("/v1/payments/" + payId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"success\"}"))
                .andExpect(status().isAccepted());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT response_status FROM idempotency_keys WHERE id = ?", Integer.class, idemId)).isEqualTo(202);
        // Subsequent replay returns 202 replayed
        mockMvc.perform(post("/v1/payments/" + payId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"success\"}"))
                .andExpect(status().isAccepted())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"));

        // Crash after simulator already authorized the payment -> resumed same key returns 202 (not 409)
        UUID payAuth = createPayment(m, 6500L);
        jdbcTemplate.update("UPDATE payments SET status = 'authorized' WHERE id = ?", payAuth);
        String authKey = "crash-auth-" + UUID.randomUUID();
        String authHash = sha256Json("{\"method\":\"POST\",\"path\":\"/v1/payments/" + payAuth
                + "/confirm\",\"testScenario\":\"success\"}");
        jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), m.id(), authKey, authHash,
                Timestamp.from(now.minusSeconds(2)), Timestamp.from(now), Timestamp.from(now.plusSeconds(86400))
        );
        mockMvc.perform(post("/v1/payments/" + payAuth + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, authKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"success\"}"))
                .andExpect(status().isAccepted());
    }

    @Test
    void webhookRegistrationCrashWindowResumesWithoutDuplicateEndpointAndRejectsDifferentHash() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        String url = "https://example.com/wh-crash-resume";
        String otherUrl = "https://example.com/wh-other";
        String idemKey = "wh-crash-" + UUID.randomUUID();
        String sameHash = sha256Json("{\"method\":\"POST\",\"path\":\"/v1/webhook-endpoints\",\"url\":\"" + url + "\"}");
        UUID idemId = UUID.randomUUID();
        UUID opId = UUID.randomUUID();
        Instant now = Instant.now();

        jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                idemId, m.id(), idemKey, sameHash,
                Timestamp.from(now.plusSeconds(60)), Timestamp.from(now), Timestamp.from(now.plusSeconds(86400))
        );
        jdbcTemplate.update(
                """
                INSERT INTO webhook_sync_ops (
                    id, merchant_id, idempotency_key_row_id, op_type, url, hookmend_slug, sync_version,
                    status, retry_count, next_attempt_at, locked_by, locked_until, created_at, updated_at
                )
                VALUES (?, ?, ?, 'UPSERT', ?, ?, 1, 'PENDING', 0, ?, 'dead-w', ?, ?, ?)
                """,
                opId, m.id(), idemId, url, HookmendClient.sourceSlugForMerchant(m.id()),
                Timestamp.from(now), Timestamp.from(now.plusSeconds(60)),
                Timestamp.from(now), Timestamp.from(now)
        );

        // Active lease: different URL -> 422, same URL -> 409 IDEMPOTENCY_IN_PROGRESS
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + otherUrl + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_IN_PROGRESS"));

        // Expire both leases: different URL STILL 422; same URL resumes cleanly -> 201 and 1 row
        jdbcTemplate.update("UPDATE idempotency_keys SET in_progress_until = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(2)), idemId);
        jdbcTemplate.update("UPDATE webhook_sync_ops SET locked_until = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(2)), opId);

        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + otherUrl + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ?", Integer.class, m.id())).isEqualTo(1);
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"));

        // Reconciler completes a crashed op BEFORE client retries -> client retry replays 201 with 1 endpoint row
        MerchantCreds m2 = bootstrapMerchant();
        String url2 = "https://example.com/wh-rec-first";
        String key2 = "wh-rec-" + UUID.randomUUID();
        String hash2 = sha256Json("{\"method\":\"POST\",\"path\":\"/v1/webhook-endpoints\",\"url\":\"" + url2 + "\"}");
        UUID idem2 = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                idem2, m2.id(), key2, hash2,
                Timestamp.from(now.minusSeconds(2)), Timestamp.from(now), Timestamp.from(now.plusSeconds(86400))
        );
        jdbcTemplate.update(
                """
                INSERT INTO webhook_sync_ops (
                    id, merchant_id, idempotency_key_row_id, op_type, url, hookmend_slug, sync_version,
                    status, retry_count, next_attempt_at, locked_by, locked_until, created_at, updated_at
                )
                VALUES (?, ?, ?, 'UPSERT', ?, ?, 1, 'PENDING', 0, ?, 'dead-w2', ?, ?, ?)
                """,
                UUID.randomUUID(), m2.id(), idem2, url2, HookmendClient.sourceSlugForMerchant(m2.id()),
                Timestamp.from(now.minusSeconds(5)), Timestamp.from(now.minusSeconds(2)),
                Timestamp.from(now.minusSeconds(5)), Timestamp.from(now.minusSeconds(5))
        );
        assertThat(webhookSyncReconciler.reconcileOnce().completed()).isEqualTo(1);
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m2.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url2 + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ?", Integer.class, m2.id())).isEqualTo(1);
    }

    private static String sha256Json(String canonicalJson) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(canonicalJson.getBytes(StandardCharsets.UTF_8)));
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"NTX Merchant " + UUID.randomUUID() + "\"}"))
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

    private int signedProcessorCallback(String rawJson) throws Exception {
        byte[] raw = rawJson.getBytes(StandardCharsets.UTF_8);
        String eventId = objectMapper.readTree(raw).get("eventId").asString();
        String ts = String.valueOf(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(PROC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + eventId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(raw);
        String sig = HexFormat.of().formatHex(mac.doFinal());
        return mockMvc.perform(post("/internal/processor-events")
                        .header("X-Rayspay-Timestamp", ts)
                        .header("X-Rayspay-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andReturn().getResponse().getStatus();
    }

    private static void sleepMs(long ms) {
        if (ms > 0) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void handleSources(HttpExchange exchange) throws IOException {
        sleepMs(HOOKMEND_DELAY_MS.get());
        int override = HOOKMEND_SOURCE_STATUS.get();
        if (override > 0) {
            exchange.getRequestBody().readAllBytes();
            send(exchange, override, "{\"error\":\"stub_error\"}");
            return;
        }
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if ("POST".equals(method)) {
            JsonNode body = STUB_MAPPER.readTree(raw);
            String slug = body.path("slug").asString();
            String url = body.path("downstreamUrl").asString();
            LAST_UPSERT_URL.set(url);
            if (SOURCES_BY_SLUG.containsKey(slug)) {
                send(exchange, 409, "{\"code\":\"SOURCE_EXISTS\"}");
                return;
            }
            String id = "src-" + UUID.randomUUID();
            SOURCES_BY_SLUG.put(slug, id);
            SOURCE_URLS_BY_ID.put(id, url);
            SOURCE_ACTIVE_BY_ID.put(id, true);
            send(exchange, 201, "{\"_id\":\"" + id + "\",\"slug\":\"" + slug + "\",\"active\":true}");
        } else if ("GET".equals(method)) {
            String slug = query != null && query.startsWith("slug=") ? query.substring(5) : "";
            String id = SOURCES_BY_SLUG.get(slug);
            if (id == null) {
                send(exchange, 200, "[]");
            } else {
                send(exchange, 200, "[{\"_id\":\"" + id + "\",\"slug\":\"" + slug + "\",\"active\":"
                        + SOURCE_ACTIVE_BY_ID.getOrDefault(id, true) + "}]");
            }
        } else if ("PATCH".equals(method)) {
            String id = path.substring("/api/sources/".length());
            JsonNode body = STUB_MAPPER.readTree(raw);
            String url = body.path("downstreamUrl").asString();
            SOURCE_URLS_BY_ID.put(id, url);
            SOURCE_ACTIVE_BY_ID.put(id, true);
            LAST_UPSERT_URL.set(url);
            String realSlug = SOURCES_BY_SLUG.entrySet().stream()
                    .filter(e -> id.equals(e.getValue()))
                    .map(Map.Entry::getKey)
                    .findFirst()
                    .orElse("m-patched");
            send(exchange, 200, "{\"_id\":\"" + id + "\",\"slug\":\"" + realSlug + "\",\"active\":true}");
        } else if ("DELETE".equals(method)) {
            String id = path.substring("/api/sources/".length());
            SOURCE_ACTIVE_BY_ID.put(id, false);
            send(exchange, 204, "");
        } else {
            send(exchange, 404, "{}");
        }
    }

    private static void handleSchemas(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        send(exchange, 201, "{\"ok\":true}");
    }

    private static void handleIngest(HttpExchange exchange) throws IOException {
        sleepMs(HOOKMEND_DELAY_MS.get());
        exchange.getRequestBody().readAllBytes();
        String deliveryId = exchange.getRequestHeaders().getFirst(HookmendClient.DELIVERY_HEADER);
        if (deliveryId != null) {
            INGEST_DELIVERY_IDS.add(deliveryId);
        }
        int status = HOOKMEND_INGEST_STATUS.get();
        send(exchange, status, status >= 200 && status < 300 ? "{\"ok\":true}" : "{\"error\":\"fail\"}");
    }

    private static void handleAuthorize(HttpExchange exchange) throws IOException {
        sleepMs(SIM_DELAY_MS.get());
        exchange.getRequestBody().readAllBytes();
        String reqId = exchange.getRequestHeaders().getFirst(SimulatorClient.REQUEST_ID_HEADER);
        if (reqId != null) {
            SIM_REQUEST_IDS.add(reqId);
        }
        int status = SIM_STATUS.get();
        send(exchange, status, status == 202 ? "{\"result\":\"accepted\"}" : "{\"error\":\"fail\"}");
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (status == 204) {
            exchange.sendResponseHeaders(204, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private record MerchantCreds(UUID id, String apiKey) {
    }
}
