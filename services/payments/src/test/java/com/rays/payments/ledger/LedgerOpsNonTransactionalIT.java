package com.rays.payments.ledger;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.processor.ProcessorEventController;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full PR 2 integration suite against a controllable LedgerGuard stub with a tiny DB pool (size=2,
 * connection-timeout=1500ms) verifying zero idle-in-transaction, concurrency, in-progress replay,
 * idempotency crash-window resume, 429/408 Retry-After, immutable snapshots, NEEDS_REVIEW blocking
 * and admin retry, unexpected 409, permanent error after reversal request, capture vs refund race,
 * and durable auto-capture.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class LedgerOpsNonTransactionalIT {

    private static final String ADMIN_TOKEN = "lo-it-admin-token-at-least-32-chars!!!!!!!";
    private static final String PROC_SECRET = "lo-it-processor-secret-at-least-32-bytes!!";
    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();

    private static final Map<String, UUID> JOURNAL_BY_IDEM_KEY = new ConcurrentHashMap<>();
    private static final Map<UUID, UUID> REV_REQ_BY_JOURNAL = new ConcurrentHashMap<>();
    private static final Map<UUID, UUID> REV_JOURNAL_BY_ORIGINAL = new ConcurrentHashMap<>();
    private static final Map<String, UUID> ACCOUNT_BY_CODE = new ConcurrentHashMap<>();
    private static final List<JsonNode> POSTED_JOURNAL_BODIES = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger JOURNAL_POST_COUNT = new AtomicInteger(0);
    private static final AtomicInteger REV_REQ_POST_COUNT = new AtomicInteger(0);
    private static final AtomicInteger REV_APPROVE_POST_COUNT = new AtomicInteger(0);

    private static final AtomicLong STUB_DELAY_MS = new AtomicLong(0L);
    private static final AtomicInteger JOURNAL_OVERRIDE_STATUS = new AtomicInteger(0);
    private static final AtomicInteger REV_REQ_OVERRIDE_STATUS = new AtomicInteger(0);
    private static final AtomicInteger REV_APPROVE_OVERRIDE_STATUS = new AtomicInteger(0);
    private static volatile boolean ACCOUNT_BAD_RESPONSE = false;
    private static volatile boolean JOURNAL_BAD_RESPONSE = false;
    private static volatile String RETRY_AFTER_HEADER = null;
    private static volatile CountDownLatch JOURNAL_ENTERED = new CountDownLatch(1);
    private static volatile CountDownLatch JOURNAL_GATE = new CountDownLatch(0);
    private static volatile CountDownLatch REV_ENTERED = new CountDownLatch(1);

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
        stubServer.createContext("/api/v1/accounts", LedgerOpsNonTransactionalIT::handleAccounts);
        stubServer.createContext("/api/v1/journals", LedgerOpsNonTransactionalIT::handleJournals);
        stubServer.createContext("/api/v1/reversal-requests", LedgerOpsNonTransactionalIT::handleReversalRequests);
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
        STUB_DELAY_MS.set(0L);
        JOURNAL_OVERRIDE_STATUS.set(0);
        REV_REQ_OVERRIDE_STATUS.set(0);
        REV_APPROVE_OVERRIDE_STATUS.set(0);
        ACCOUNT_BAD_RESPONSE = false;
        JOURNAL_BAD_RESPONSE = false;
        RETRY_AFTER_HEADER = null;
        JOURNAL_ENTERED = new CountDownLatch(1);
        JOURNAL_GATE = new CountDownLatch(0);
        REV_ENTERED = new CountDownLatch(1);
        POSTED_JOURNAL_BODIES.clear();
        JOURNAL_POST_COUNT.set(0);
        REV_REQ_POST_COUNT.set(0);
        REV_APPROVE_POST_COUNT.set(0);
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 2);
        registry.add("spring.datasource.hikari.connection-timeout", () -> 1500);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> PROC_SECRET);
        registry.add("payments.checkout.internal-secret", () -> "lo-it-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.simulator.shared-secret", () -> "lo-it-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "lo-it-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "lo-it-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.base-url", () -> stubBaseUrl);
        registry.add("payments.ledger.jwt-secret", () -> "lo-it-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.ledger.read-timeout-ms", () -> 5000);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.ledger-ops.enabled", () -> false);
        registry.add("payments.ledger-ops.max-attempts", () -> 2);
        registry.add("payments.ledger-ops.lease-ms", () -> 3000);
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
    private LedgerOpWorker ledgerOpWorker;

    @Test
    void slowLedgerNeverHoldsIdleInTransactionForCaptureAutoCaptureOrRefund() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID payCap = createPayment(m, 10000L, "manual");
        authorize(payCap);

        UUID payAuto = createPayment(m, 12000L, "automatic");
        authorize(payAuto); // enqueues auto-capture in ledger_ops (zero HTTP on callback thread)
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_ops WHERE payment_id = ? AND op_type = 'CAPTURE' AND status = 'PENDING'",
                Integer.class, payAuto)).isEqualTo(1);

        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            // 1) Slow manual capture + concurrent unrelated GET
            STUB_DELAY_MS.set(2200L);
            JOURNAL_ENTERED = new CountDownLatch(1);
            Future<Integer> capF = pool.submit(() -> mockMvc.perform(post("/v1/payments/" + payCap + "/capture")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "slow-cap-" + UUID.randomUUID()))
                    .andReturn().getResponse().getStatus());
            assertThat(JOURNAL_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(countIdleInTransactionDirect()).isZero();
            assertThat(mockMvc.perform(get("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                    .andReturn().getResponse().getStatus()).isEqualTo(200);
            assertThat(capF.get(10, TimeUnit.SECONDS)).isEqualTo(200);

            // 2) Slow auto-capture via worker + concurrent unrelated GET
            JOURNAL_ENTERED = new CountDownLatch(1);
            Future<LedgerOpWorker.WorkerStats> autoF = pool.submit(() -> ledgerOpWorker.processPendingOnce());
            assertThat(JOURNAL_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(countIdleInTransactionDirect()).isZero();
            assertThat(mockMvc.perform(get("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                    .andReturn().getResponse().getStatus()).isEqualTo(200);
            assertThat(autoF.get(10, TimeUnit.SECONDS).completed()).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM payments WHERE id = ?", String.class, payAuto)).isEqualTo("captured");

            // 3) Slow refund + concurrent unrelated GET
            REV_ENTERED = new CountDownLatch(1);
            Future<Integer> refF = pool.submit(() -> mockMvc.perform(post("/v1/payments/" + payCap + "/refunds")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "slow-ref-" + UUID.randomUUID()))
                    .andReturn().getResponse().getStatus());
            assertThat(REV_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(countIdleInTransactionDirect()).isZero();
            assertThat(mockMvc.perform(get("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                    .andReturn().getResponse().getStatus()).isEqualTo(200);
            assertThat(refF.get(10, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCapturesInProgressReplayCaptureVsRefundRaceAndCrashResume() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID p = createPayment(m, 9000L, "manual");
        authorize(p);

        String sameKey = "pause-cap-" + UUID.randomUUID();
        JOURNAL_ENTERED = new CountDownLatch(1);
        JOURNAL_GATE = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            Future<Integer> winner = pool.submit(() -> mockMvc.perform(post("/v1/payments/" + p + "/capture")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, sameKey))
                    .andReturn().getResponse().getStatus());
            assertThat(JOURNAL_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();

            // Same key while paused -> 409 IDEMPOTENCY_IN_PROGRESS
            mockMvc.perform(post("/v1/payments/" + p + "/capture")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, sameKey))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("IDEMPOTENCY_IN_PROGRESS"));

            // Refund racing capture while capture is in flight -> 409, zero reversal calls
            mockMvc.perform(post("/v1/payments/" + p + "/refunds")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "race-ref-" + UUID.randomUUID()))
                    .andExpect(status().isConflict());
            assertThat(REV_REQ_POST_COUNT.get()).isZero();

            // 7 competing captures with different keys -> all 409
            List<Future<Integer>> losers = new ArrayList<>();
            for (int i = 0; i < 7; i++) {
                losers.add(pool.submit(() -> mockMvc.perform(post("/v1/payments/" + p + "/capture")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "lose-" + UUID.randomUUID()))
                        .andReturn().getResponse().getStatus()));
            }
            for (Future<Integer> f : losers) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo(409);
            }

            JOURNAL_GATE.countDown();
            assertThat(winner.get(5, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);

            // Replay same key after completion -> 200 Idempotent-Replayed: true
            mockMvc.perform(post("/v1/payments/" + p + "/capture")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, sameKey))
                    .andExpect(status().isOk())
                    .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"));
        } finally {
            JOURNAL_GATE.countDown();
            pool.shutdownNow();
        }

        // Crash-window resume: expired in_progress_until on completed op replays 200; wrong hash 422
        UUID pResume = createPayment(m, 4500L, "manual");
        authorize(pResume);
        String rKey = "res-cap-" + UUID.randomUUID();
        String rHash = sha256("{\"method\":\"POST\",\"path\":\"/v1/payments/" + pResume + "/capture\"}");
        UUID rIdemId = UUID.randomUUID();
        Instant now = Instant.now();
        jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                rIdemId, m.id(), rKey, rHash,
                Timestamp.from(now.minusSeconds(2)), Timestamp.from(now), Timestamp.from(now.plusSeconds(86400))
        );
        // Wrong hash on expired in_progress_until must still be rejected with 422
        UUID pWrongHash = createPayment(m, 4600L, "manual");
        authorize(pWrongHash);
        String whKey = "res-wh-" + UUID.randomUUID();
        String whHash = sha256("{\"method\":\"POST\",\"path\":\"/v1/payments/different-id/capture\"}");
        jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), m.id(), whKey, whHash,
                Timestamp.from(now.minusSeconds(2)), Timestamp.from(now), Timestamp.from(now.plusSeconds(86400))
        );
        mockMvc.perform(post("/v1/payments/" + pWrongHash + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, whKey))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        // Resume with same key succeeds 200 and posts 1 journal
        mockMvc.perform(post("/v1/payments/" + pResume + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, rKey))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT response_status FROM idempotency_keys WHERE id = ?", Integer.class, rIdemId)).isEqualTo(200);
    }

    @Test
    void crashAtEachStepRecoversWithSingleJournalPerCaptureAndRefund() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        Instant past = Instant.now().minusSeconds(10);

        // 1) Crash BEFORE journal post: expired PENDING capture op with no journal in LedgerGuard -> worker posts 1
        UUID pBefore = createPayment(m, 6100L, "manual");
        authorize(pBefore);
        UUID opBefore = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    retry_count, max_attempts, locked_by, locked_until, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'CAPTURE', 'PENDING', 'test', 'Crash before post', ?,
                        6100, 122, 6100, 5978, 'merchant', 'INR',
                        0, 2, 'dead-worker', ?, ?, ?, ?)
                """,
                opBefore, pBefore, "capture:" + pBefore,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, pBefore)).isEqualTo("captured");
        assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);

        // 2) Crash AFTER journal post, BEFORE TX 2 commit: journal already recorded in stub under capture:<id>
        UUID pAfter = createPayment(m, 6200L, "manual");
        authorize(pAfter);
        String afterRef = "capture:" + pAfter;
        UUID existingJournalId = UUID.randomUUID();
        JOURNAL_BY_IDEM_KEY.put(afterRef, existingJournalId);
        UUID opAfter = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    retry_count, max_attempts, locked_by, locked_until, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'CAPTURE', 'PENDING', 'test', 'Crash after post', ?,
                        6200, 124, 6200, 6076, 'merchant', 'INR',
                        0, 2, 'dead-worker', ?, ?, ?, ?)
                """,
                opAfter, pAfter, afterRef,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );
        int journalCountBeforeReplay = JOURNAL_POST_COUNT.get();
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(journalCountBeforeReplay);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ledger_capture_journal_id FROM payments WHERE id = ?", UUID.class, pAfter))
                .isEqualTo(existingJournalId);

        // 3) Crash AFTER refund approval, BEFORE TX 2 commit: stub already has reversal journal for reqId
        UUID pRefAfter = createPayment(m, 6300L, "manual");
        authorize(pRefAfter);
        mockMvc.perform(post("/v1/payments/" + pRefAfter + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ra-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk());
        UUID capJId = jdbcTemplate.queryForObject(
                "SELECT ledger_capture_journal_id FROM payments WHERE id = ?", UUID.class, pRefAfter);
        UUID savedReqId = UUID.randomUUID();
        UUID existingRevJournalId = UUID.randomUUID();
        REV_REQ_BY_JOURNAL.put(capJId, savedReqId);
        REV_JOURNAL_BY_ORIGINAL.put(capJId, existingRevJournalId);
        UUID opRefAfter = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    capture_journal_id, reversal_request_id, retry_count, max_attempts, locked_by, locked_until,
                    next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'REFUND', 'PENDING', 'test', 'Crash after approve', ?,
                        6300, 126, 6300, 6174, 'merchant', 'INR',
                        ?, ?, 0, 2, 'dead-worker', ?, ?, ?, ?)
                """,
                opRefAfter, pRefAfter, "refund:" + pRefAfter, capJId, savedReqId,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );
        int revReqBefore = REV_REQ_POST_COUNT.get();
        int revApproveBefore = REV_APPROVE_POST_COUNT.get();
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(REV_REQ_POST_COUNT.get()).isEqualTo(revReqBefore);
        assertThat(REV_APPROVE_POST_COUNT.get()).isEqualTo(revApproveBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ledger_refund_journal_id FROM payments WHERE id = ?", UUID.class, pRefAfter))
                .isEqualTo(existingRevJournalId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, pRefAfter)).isEqualTo("refunded");
    }

    @Test
    void retryAfter429And408ImmutableSnapshotNeedsReviewAndAdminRetry() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID p = createPayment(m, 10000L, "manual"); // 10000 paise, fee 200, net 9800
        authorize(p);

        // 1) 429 with Retry-After seconds (5) -> 503, op stays PENDING, next_attempt_at ~+5s
        JOURNAL_OVERRIDE_STATUS.set(429);
        RETRY_AFTER_HEADER = "5";
        Instant before429 = Instant.now();
        mockMvc.perform(post("/v1/payments/" + p + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "cap-429-" + UUID.randomUUID()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_UNAVAILABLE"));
        Instant nextAttemptSec = jdbcTemplate.queryForObject(
                "SELECT next_attempt_at FROM ledger_ops WHERE payment_id = ?", Timestamp.class, p).toInstant();
        assertThat(nextAttemptSec).isAfter(before429.plusSeconds(3));

        // 2) Mutate payments.amount_paise & fee_payer directly in DB (simulating rule change between retries)
        jdbcTemplate.update("UPDATE payments SET amount_paise = 77777, fee_payer = 'customer' WHERE id = ?", p);

        // 3) Retry hits 408 with HTTP-date Retry-After -> retry_count reaches max_attempts (2) -> NEEDS_REVIEW
        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                Instant.now().plusSeconds(12).atOffset(ZoneOffset.UTC));
        JOURNAL_OVERRIDE_STATUS.set(408);
        RETRY_AFTER_HEADER = httpDate;
        jdbcTemplate.update("UPDATE ledger_ops SET next_attempt_at = ? WHERE payment_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), p);
        ledgerOpWorker.processPendingOnce();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE payment_id = ?", String.class, p)).isEqualTo("NEEDS_REVIEW");

        // NEEDS_REVIEW blocks any new operation on that payment
        mockMvc.perform(post("/v1/payments/" + p + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "blk-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LEDGER_OP_NEEDS_REVIEW"));

        // Admin lists NEEDS_REVIEW and retries it
        MvcResult listRes = mockMvc.perform(get("/v1/admin/ledger-ops?status=NEEDS_REVIEW")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(listRes.getResponse().getContentAsString()).get("data");
        assertThat(data.toString()).contains(p.toString());
        UUID opId = jdbcTemplate.queryForObject("SELECT id FROM ledger_ops WHERE payment_id = ?", UUID.class, p);

        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.retryCount").value(0));

        // Verify audit entry recorded
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'ledger_op.retried' AND target_id = ?",
                Integer.class, opId.toString())).isEqualTo(1);

        // Recover LedgerGuard -> worker posts using ORIGINAL saved snapshot (10000 / 200 / 9800), NOT 77777!
        JOURNAL_OVERRIDE_STATUS.set(0);
        RETRY_AFTER_HEADER = null;
        POSTED_JOURNAL_BODIES.clear();
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(POSTED_JOURNAL_BODIES).hasSize(1);
        long postedDebit = POSTED_JOURNAL_BODIES.getFirst().get("postings").get(0).get("amountPaise").asLong();
        assertThat(postedDebit).isEqualTo(10000L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, p)).isEqualTo("captured");
    }

    @Test
    void unexpected409AndPermanentErrorAfterReversalRequestGoToNeedsReviewAndCheckpointReused() throws Exception {
        MerchantCreds m = bootstrapMerchant();

        // 1) Unexpected 409 on capture -> NEEDS_REVIEW
        UUID p409 = createPayment(m, 5000L, "manual");
        authorize(p409);
        JOURNAL_OVERRIDE_STATUS.set(409);
        mockMvc.perform(post("/v1/payments/" + p409 + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "u409-" + UUID.randomUUID()))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_REJECTED"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE payment_id = ?", String.class, p409)).isEqualTo("NEEDS_REVIEW");
        JOURNAL_OVERRIDE_STATUS.set(0);

        // 2) Refund crash between step 1 and step 2: permanent 400 on approve -> NEEDS_REVIEW + checkpointed requestId
        UUID pRef = createPayment(m, 8000L, "manual");
        authorize(pRef);
        mockMvc.perform(post("/v1/payments/" + pRef + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "rcap-" + UUID.randomUUID()))
                .andExpect(status().isOk());

        REV_APPROVE_OVERRIDE_STATUS.set(400);
        mockMvc.perform(post("/v1/payments/" + pRef + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "rperm-" + UUID.randomUUID()))
                .andExpect(status().isBadGateway());
        Map<String, Object> refOp = jdbcTemplate.queryForMap(
                "SELECT id, status, reversal_request_id FROM ledger_ops WHERE payment_id = ? AND op_type = 'REFUND'", pRef);
        assertThat(refOp.get("status")).isEqualTo("NEEDS_REVIEW");
        assertThat(refOp.get("reversal_request_id")).isNotNull();
        int revReqCountAfterStep1 = REV_REQ_POST_COUNT.get();

        // Admin retries -> reuses checkpointed reversal_request_id (ZERO extra reversal-request POSTs!)
        REV_APPROVE_OVERRIDE_STATUS.set(0);
        mockMvc.perform(post("/v1/admin/ledger-ops/" + refOp.get("id") + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(REV_REQ_POST_COUNT.get()).isEqualTo(revReqCountAfterStep1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, pRef)).isEqualTo("refunded");
    }

    @Test
    void finalDbWriteFailsRepeatedlyForCaptureCountsRetriesAppliesBackoffMovesToNeedsReviewAndAdminRetrySucceeds() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID p = createPayment(m, 5500L, "manual");
        authorize(p);

        UUID opId = UUID.randomUUID();
        Instant past = Instant.now().minusSeconds(1);
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    retry_count, max_attempts, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'CAPTURE', 'PENDING', 'test', 'DB fail capture', ?,
                        5500, 110, 5500, 5390, 'merchant', 'INR',
                        0, 2, ?, ?, ?)
                """,
                opId, p, "capture:" + p,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );

        String fnName = "fail_cap_tx2_" + p.toString().replace("-", "");
        String trgName = "trg_" + fnName;
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION %s() RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.event_type = 'payment.captured' AND NEW.aggregate_id = '%s'::uuid THEN
                        RAISE EXCEPTION 'simulated capture TX2 DB failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                """.formatted(fnName, p));
        jdbcTemplate.execute("""
                CREATE TRIGGER %s
                BEFORE INSERT ON outbox_events
                FOR EACH ROW EXECUTE FUNCTION %s();
                """.formatted(trgName, fnName));
        try {
            // Attempt 1: journal committed in stub, TX 2 fails -> retry_count=1, backoff, lease released, PENDING
            Instant beforeAttempt1 = Instant.now();
            assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
            Map<String, Object> row1 = jdbcTemplate.queryForMap(
                    "SELECT status, retry_count, next_attempt_at, locked_by, last_error FROM ledger_ops WHERE id = ?", opId);
            assertThat(row1.get("status")).isEqualTo("PENDING");
            assertThat(row1.get("retry_count")).isEqualTo(1);
            assertThat(row1.get("locked_by")).isNull();
            assertThat(((Timestamp) row1.get("next_attempt_at")).toInstant())
                    .isAfter(beforeAttempt1.plusMillis(200));
            assertThat(row1.get("last_error").toString()).startsWith("unexpected_");
            assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM payments WHERE id = ?", String.class, p)).isEqualTo("authorized");

            // Attempt 2: reaches max_attempts (2) -> NEEDS_REVIEW (never FAILED), still 1 journal
            jdbcTemplate.update("UPDATE ledger_ops SET next_attempt_at = ? WHERE id = ?",
                    Timestamp.from(Instant.now().minusSeconds(1)), opId);
            assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
            Map<String, Object> row2 = jdbcTemplate.queryForMap(
                    "SELECT status, retry_count, locked_by FROM ledger_ops WHERE id = ?", opId);
            assertThat(row2.get("status")).isEqualTo("NEEDS_REVIEW");
            assertThat(row2.get("retry_count")).isEqualTo(2);
            assertThat(row2.get("locked_by")).isNull();
            assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + trgName + " ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
        }

        // Remove cause -> admin retry -> completes cleanly with STILL exactly 1 journal
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.retryCount").value(0));
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, p)).isEqualTo("captured");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE id = ?", String.class, opId)).isEqualTo("COMPLETED");
    }

    @Test
    void finalDbWriteFailsRepeatedlyForRefundCountsRetriesAppliesBackoffMovesToNeedsReviewAndAdminRetrySucceeds() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID p = createPayment(m, 6600L, "manual");
        authorize(p);
        mockMvc.perform(post("/v1/payments/" + p + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "dbf-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk());
        UUID capJournalId = jdbcTemplate.queryForObject(
                "SELECT ledger_capture_journal_id FROM payments WHERE id = ?", UUID.class, p);

        UUID opId = UUID.randomUUID();
        Instant past = Instant.now().minusSeconds(1);
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    capture_journal_id, retry_count, max_attempts, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'REFUND', 'PENDING', 'test', 'DB fail refund', ?,
                        6600, 132, 6600, 6468, 'merchant', 'INR',
                        ?, 0, 2, ?, ?, ?)
                """,
                opId, p, "refund:" + p, capJournalId,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );

        String fnName = "fail_ref_tx2_" + p.toString().replace("-", "");
        String trgName = "trg_" + fnName;
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION %s() RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.event_type = 'payment.refunded' AND NEW.aggregate_id = '%s'::uuid THEN
                        RAISE EXCEPTION 'simulated refund TX2 DB failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                """.formatted(fnName, p));
        jdbcTemplate.execute("""
                CREATE TRIGGER %s
                BEFORE INSERT ON outbox_events
                FOR EACH ROW EXECUTE FUNCTION %s();
                """.formatted(trgName, fnName));
        try {
            // Attempt 1: reversal created & approved in stub, TX 2 fails -> retry_count=1, backoff, PENDING
            Instant beforeAttempt1 = Instant.now();
            assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
            Map<String, Object> row1 = jdbcTemplate.queryForMap(
                    "SELECT status, retry_count, next_attempt_at, locked_by, last_error, reversal_request_id FROM ledger_ops WHERE id = ?", opId);
            assertThat(row1.get("status")).isEqualTo("PENDING");
            assertThat(row1.get("retry_count")).isEqualTo(1);
            assertThat(row1.get("locked_by")).isNull();
            assertThat(row1.get("reversal_request_id")).isNotNull();
            assertThat(((Timestamp) row1.get("next_attempt_at")).toInstant())
                    .isAfter(beforeAttempt1.plusMillis(200));
            assertThat(row1.get("last_error").toString()).startsWith("unexpected_");
            assertThat(REV_REQ_POST_COUNT.get()).isEqualTo(1);
            assertThat(REV_APPROVE_POST_COUNT.get()).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM payments WHERE id = ?", String.class, p)).isEqualTo("captured");

            // Attempt 2: reaches max_attempts (2) -> NEEDS_REVIEW (never FAILED), still 1 reversal request & 1 journal
            jdbcTemplate.update("UPDATE ledger_ops SET next_attempt_at = ? WHERE id = ?",
                    Timestamp.from(Instant.now().minusSeconds(1)), opId);
            assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
            Map<String, Object> row2 = jdbcTemplate.queryForMap(
                    "SELECT status, retry_count, locked_by FROM ledger_ops WHERE id = ?", opId);
            assertThat(row2.get("status")).isEqualTo("NEEDS_REVIEW");
            assertThat(row2.get("retry_count")).isEqualTo(2);
            assertThat(row2.get("locked_by")).isNull();
            assertThat(REV_REQ_POST_COUNT.get()).isEqualTo(1);
            assertThat(REV_APPROVE_POST_COUNT.get()).isEqualTo(1);
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + trgName + " ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
        }

        // Remove cause -> admin retry -> completes cleanly with STILL 1 reversal request & 1 reversal journal
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.retryCount").value(0));
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(REV_REQ_POST_COUNT.get()).isEqualTo(1);
        assertThat(REV_APPROVE_POST_COUNT.get()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, p)).isEqualTo("refunded");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE id = ?", String.class, opId)).isEqualTo("COMPLETED");
    }

    @Test
    void accountCreationAndResponseParsingFailuresCountAttemptsApplyBackoffAndMoveToNeedsReview() throws Exception {
        Instant past = Instant.now().minusSeconds(1);

        // Case A: Account creation response parsing fails (non-LedgerCallException RuntimeException)
        MerchantCreds mAcct = bootstrapMerchant();
        UUID pAcct = createPayment(mAcct, 4100L, "manual");
        authorize(pAcct);
        UUID opAcct = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    retry_count, max_attempts, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'CAPTURE', 'PENDING', 'test', 'Bad account response', ?,
                        4100, 82, 4100, 4018, 'merchant', 'INR',
                        0, 2, ?, ?, ?)
                """,
                opAcct, pAcct, "capture:" + pAcct,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );
        ACCOUNT_BAD_RESPONSE = true;
        Instant beforeAcct1 = Instant.now();
        assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
        Map<String, Object> acctRow1 = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, next_attempt_at, last_error FROM ledger_ops WHERE id = ?", opAcct);
        assertThat(acctRow1.get("status")).isEqualTo("PENDING");
        assertThat(acctRow1.get("retry_count")).isEqualTo(1);
        assertThat(((Timestamp) acctRow1.get("next_attempt_at")).toInstant())
                .isAfter(beforeAcct1.plusMillis(200));
        assertThat(acctRow1.get("last_error").toString()).startsWith("unexpected_");
        assertThat(JOURNAL_POST_COUNT.get()).isZero();

        jdbcTemplate.update("UPDATE ledger_ops SET next_attempt_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), opAcct);
        assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE id = ?", String.class, opAcct)).isEqualTo("NEEDS_REVIEW");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT retry_count FROM ledger_ops WHERE id = ?", Integer.class, opAcct)).isEqualTo(2);

        ACCOUNT_BAD_RESPONSE = false;
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opAcct + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, pAcct)).isEqualTo("captured");

        // Case B: Journal committed in stub, but response parsing fails (non-LedgerCallException RuntimeException)
        JOURNAL_POST_COUNT.set(0);
        MerchantCreds mParse = bootstrapMerchant();
        UUID pParse = createPayment(mParse, 4200L, "manual");
        authorize(pParse);
        UUID opParse = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    retry_count, max_attempts, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'CAPTURE', 'PENDING', 'test', 'Bad journal response', ?,
                        4200, 84, 4200, 4116, 'merchant', 'INR',
                        0, 2, ?, ?, ?)
                """,
                opParse, pParse, "capture:" + pParse,
                Timestamp.from(past), Timestamp.from(past), Timestamp.from(past)
        );
        JOURNAL_BAD_RESPONSE = true;
        Instant beforeParse1 = Instant.now();
        assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
        Map<String, Object> parseRow1 = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, next_attempt_at, last_error FROM ledger_ops WHERE id = ?", opParse);
        assertThat(parseRow1.get("status")).isEqualTo("PENDING");
        assertThat(parseRow1.get("retry_count")).isEqualTo(1);
        assertThat(((Timestamp) parseRow1.get("next_attempt_at")).toInstant())
                .isAfter(beforeParse1.plusMillis(200));
        assertThat(parseRow1.get("last_error").toString()).startsWith("unexpected_");
        assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);

        jdbcTemplate.update("UPDATE ledger_ops SET next_attempt_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), opParse);
        assertThat(ledgerOpWorker.processPendingOnce().failed()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE id = ?", String.class, opParse)).isEqualTo("NEEDS_REVIEW");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT retry_count FROM ledger_ops WHERE id = ?", Integer.class, opParse)).isEqualTo(2);

        JOURNAL_BAD_RESPONSE = false;
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opParse + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());
        assertThat(ledgerOpWorker.processPendingOnce().completed()).isEqualTo(1);
        assertThat(JOURNAL_POST_COUNT.get()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, pParse)).isEqualTo("captured");
    }

    @Test
    void closeNeedsReviewOpRequiresReasonAuditsUnblocksPaymentAndRejectsInvalidStatesAndKeyReplay() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID p = createPayment(m, 5100L, "manual");
        authorize(p);

        // Move a capture op into NEEDS_REVIEW via unexpected 409
        String origKey = "close-orig-" + UUID.randomUUID();
        JOURNAL_OVERRIDE_STATUS.set(409);
        mockMvc.perform(post("/v1/payments/" + p + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, origKey))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_REJECTED"));
        JOURNAL_OVERRIDE_STATUS.set(0);

        UUID opId = jdbcTemplate.queryForObject(
                "SELECT id FROM ledger_ops WHERE payment_id = ? AND status = 'NEEDS_REVIEW'", UUID.class, p);

        // Missing admin token -> 401
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/close")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Should fail without token\"}"))
                .andExpect(status().isUnauthorized());

        // Blank reason -> 400 INVALID_REQUEST (op stays NEEDS_REVIEW)
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/close")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE id = ?", String.class, opId)).isEqualTo("NEEDS_REVIEW");

        // Missing op ID -> 404 NOT_FOUND
        mockMvc.perform(post("/v1/admin/ledger-ops/" + UUID.randomUUID() + "/close")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Missing op check\"}"))
                .andExpect(status().isNotFound());

        // Closing a PENDING op -> 409 INVALID_LEDGER_OP_STATE
        UUID pPending = createPayment(m, 5200L, "manual");
        authorize(pPending);
        UUID pendingOpId = UUID.randomUUID();
        Instant now = Instant.now();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
                    amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
                    retry_count, max_attempts, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, 'CAPTURE', 'PENDING', 'test', 'Pending op', ?,
                        5200, 104, 5200, 5096, 'merchant', 'INR',
                        0, 2, ?, ?, ?)
                """,
                pendingOpId, pPending, "capture:" + pPending,
                Timestamp.from(now.plusSeconds(60)), Timestamp.from(now), Timestamp.from(now)
        );
        mockMvc.perform(post("/v1/admin/ledger-ops/" + pendingOpId + "/close")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Cannot close pending\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_LEDGER_OP_STATE"));

        // Close NEEDS_REVIEW op with valid reason -> 200 CLOSED, audited, payments.status untouched
        String closeReason = "Verified manually in LedgerGuard: no journal posted";
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/close")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + closeReason + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.closedBy").value("admin"))
                .andExpect(jsonPath("$.closeReason").value(closeReason))
                .andExpect(jsonPath("$.closedAt").isNotEmpty());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, p)).isEqualTo("authorized");

        // Appears in GET /v1/admin/ledger-ops?status=CLOSED
        MvcResult closedList = mockMvc.perform(get("/v1/admin/ledger-ops?status=CLOSED")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(closedList.getResponse().getContentAsString()).contains(opId.toString());

        // Audit row recorded atomically and hash chain remains valid
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'ledger_op.closed' AND target_id = ?",
                Integer.class, opId.toString())).isEqualTo(1);
        mockMvc.perform(get("/v1/admin/audit/verify")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        // Repeat /close or /retry on CLOSED op -> 409 INVALID_LEDGER_OP_STATE
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/close")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Double close\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_LEDGER_OP_STATE"));
        mockMvc.perform(post("/v1/admin/ledger-ops/" + opId + "/retry")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_LEDGER_OP_STATE"));

        // Replaying the original Idempotency-Key after expiry -> 409 LEDGER_OP_CLOSED (never silently re-runs)
        jdbcTemplate.update(
                "UPDATE idempotency_keys SET in_progress_until = ? WHERE merchant_id = ? AND key = ?",
                Timestamp.from(Instant.now().minusSeconds(2)), m.id(), origKey);
        mockMvc.perform(post("/v1/payments/" + p + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, origKey))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LEDGER_OP_CLOSED"));

        // A NEW Idempotency-Key is no longer blocked by uq_ledger_ops_payment_blocking and completes cleanly
        mockMvc.perform(post("/v1/payments/" + p + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "close-new-" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("captured"));
    }

    private int countIdleInTransactionDirect() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT COUNT(*) FROM pg_stat_activity "
                             + "WHERE datname = current_database() "
                             + "AND pid <> pg_backend_pid() "
                             + "AND state = 'idle in transaction'")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"LO Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(UUID.fromString(json.get("merchantId").asString()), json.get("apiKey").asString());
    }

    private UUID createPayment(MerchantCreds m, long amountPaise, String captureMode) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "p-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":" + amountPaise + ",\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID id = UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());
        if ("automatic".equals(captureMode)) {
            jdbcTemplate.update("UPDATE payments SET capture_mode = 'automatic' WHERE id = ?", id);
        }
        return id;
    }

    private void authorize(UUID paymentId) throws Exception {
        UUID evId = UUID.randomUUID();
        byte[] body = objectMapper.writeValueAsBytes(Map.of(
                "eventId", evId.toString(),
                "paymentId", paymentId.toString(),
                "type", "authorization_succeeded"));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(PROC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + evId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(body);
        String sig = HexFormat.of().formatHex(mac.doFinal());
        mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, ts)
                        .header(ProcessorEventController.SIGNATURE_HEADER, sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private static String sha256(String json) throws Exception {
        return HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8)));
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

    private static void handleAccounts(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if ("POST".equals(exchange.getRequestMethod())) {
            if (ACCOUNT_BAD_RESPONSE) {
                send(exchange, 201, "{\"unexpected\":\"account\"}", null);
                return;
            }
            String code = STUB_MAPPER.readTree(raw).path("code").asString();
            UUID id = ACCOUNT_BY_CODE.computeIfAbsent(code, c -> UUID.randomUUID());
            send(exchange, 201, "{\"id\":\"" + id + "\",\"code\":\"" + code
                    + "\",\"accountType\":\"ASSET\",\"currency\":\"INR\",\"balancePaise\":0}", null);
        } else {
            send(exchange, 200, "{\"content\":[],\"last\":true}", null);
        }
    }

    private static void handleJournals(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (path.endsWith("/reversal-requests")) {
            REV_ENTERED.countDown();
            sleepIfSlow();
            int ov = REV_REQ_OVERRIDE_STATUS.get();
            if (ov > 0) {
                send(exchange, ov, "{\"code\":\"stub_rev_req_err\"}", RETRY_AFTER_HEADER);
                return;
            }
            REV_REQ_POST_COUNT.incrementAndGet();
            String[] parts = path.split("/");
            UUID journalId = UUID.fromString(parts[4]);
            UUID reqId = REV_REQ_BY_JOURNAL.computeIfAbsent(journalId, k -> UUID.randomUUID());
            send(exchange, 201, "{\"id\":\"" + reqId + "\",\"journalEntryId\":\"" + journalId + "\",\"status\":\"PENDING\"}", null);
            return;
        }

        JOURNAL_ENTERED.countDown();
        try {
            JOURNAL_GATE.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        sleepIfSlow();

        int ov = JOURNAL_OVERRIDE_STATUS.get();
        if (ov > 0) {
            send(exchange, ov, "{\"code\":\"stub_journal_err\"}", RETRY_AFTER_HEADER);
            return;
        }
        String idemKey = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        JsonNode body = STUB_MAPPER.readTree(raw);
        POSTED_JOURNAL_BODIES.add(body);
        UUID jId = JOURNAL_BY_IDEM_KEY.computeIfAbsent(idemKey, k -> {
            JOURNAL_POST_COUNT.incrementAndGet();
            return UUID.randomUUID();
        });
        if (JOURNAL_BAD_RESPONSE) {
            send(exchange, 201, "{\"unexpected\":\"journal\"}", null);
            return;
        }
        send(exchange, 201, "{\"journalEntryId\":\"" + jId + "\",\"referenceId\":\"" + idemKey + "\"}", null);
    }

    private static void handleReversalRequests(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        exchange.getRequestBody().readAllBytes();
        if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/approve")) {
            int ov = REV_APPROVE_OVERRIDE_STATUS.get();
            if (ov > 0) {
                send(exchange, ov, "{\"code\":\"stub_approve_err\"}", RETRY_AFTER_HEADER);
                return;
            }
            String[] parts = path.split("/");
            UUID reqId = UUID.fromString(parts[4]);
            UUID origJournal = REV_REQ_BY_JOURNAL.entrySet().stream()
                    .filter(e -> reqId.equals(e.getValue()))
                    .map(Map.Entry::getKey)
                    .findFirst()
                    .orElse(null);
            UUID existingRev = origJournal != null ? REV_JOURNAL_BY_ORIGINAL.get(origJournal) : null;
            if (existingRev != null) {
                send(exchange, 201, "{\"journalEntryId\":\"" + existingRev + "\"}", null);
                return;
            }
            REV_APPROVE_POST_COUNT.incrementAndGet();
            UUID revId = UUID.randomUUID();
            if (origJournal != null) {
                REV_JOURNAL_BY_ORIGINAL.put(origJournal, revId);
            }
            send(exchange, 201, "{\"journalEntryId\":\"" + revId + "\"}", null);
        } else {
            send(exchange, 200, "{\"content\":[],\"last\":true}", null);
        }
    }

    private static void send(HttpExchange exchange, int status, String body, String retryAfter) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (retryAfter != null && !retryAfter.isBlank()) {
            exchange.getResponseHeaders().add("Retry-After", retryAfter);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private record MerchantCreds(UUID id, String apiKey) {
    }
}
