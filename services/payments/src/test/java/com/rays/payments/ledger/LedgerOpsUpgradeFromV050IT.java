package com.rays.payments.ledger;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.ApiKeyGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Upgrade test: seeds a PostgreSQL DB at exact v0.5.0 schema (Flyway V1–V8) with a payment
 * already captured by v0.5.0 (no ledger_ops rows), lets Spring Boot migrate to V9, and
 * verifies the v0.5.0-captured payment can be refunded cleanly with exactly one reversal journal.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class LedgerOpsUpgradeFromV050IT {

    private static final UUID MERCHANT_ID = UUID.fromString("aaaaaaaa-1111-4111-8111-111111111111");
    private static final UUID PAYMENT_ID = UUID.fromString("bbbbbbbb-2222-4222-8222-222222222222");
    private static final UUID CAPTURE_JOURNAL_ID = UUID.fromString("cccccccc-3333-4333-8333-333333333333");
    private static final ApiKeyGenerator.GeneratedApiKey GENERATED_KEY = new ApiKeyGenerator().generate();
    private static final String API_KEY = GENERATED_KEY.plaintextKey();
    private static final AtomicInteger REVERSAL_COUNT = new AtomicInteger(0);

    private static HttpServer stubServer;
    private static String stubBaseUrl;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @BeforeAll
    static void seedV050DatabaseAndStartStub() throws Exception {
        // 1) Migrate strictly to V8 (exact v0.5.0 schema)
        Flyway v8Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target("8")
                .load();
        v8Flyway.migrate();

        // 2) Insert merchant, API key, and payment ALREADY captured by v0.5.0 (before V9 ledger_ops exists)
        String keyHash = GENERATED_KEY.keyHash();
        String keyPrefix = GENERATED_KEY.keyPrefix();
        Instant now = Instant.now();
        try (var conn = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            try (var ps = conn.prepareStatement("INSERT INTO merchants (id, name, created_at) VALUES (?, ?, ?)")) {
                ps.setObject(1, MERCHANT_ID);
                ps.setString(2, "V050 Upgrade Merchant");
                ps.setTimestamp(3, Timestamp.from(now));
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement(
                    "INSERT INTO api_keys (id, merchant_id, key_prefix, key_hash, created_at) VALUES (?, ?, ?, ?, ?)")) {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, MERCHANT_ID);
                ps.setString(3, keyPrefix);
                ps.setString(4, keyHash);
                ps.setTimestamp(5, Timestamp.from(now));
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement(
                    """
                    INSERT INTO payments (
                        id, merchant_id, amount_paise, currency, status, fee_payer, customer_fee_paise,
                        capture_mode, ledger_capture_journal_id, version, created_at, updated_at
                    )
                    VALUES (?, ?, 10000, 'INR', 'captured', 'merchant', 0, 'manual', ?, 2, ?, ?)
                    """)) {
                ps.setObject(1, PAYMENT_ID);
                ps.setObject(2, MERCHANT_ID);
                ps.setObject(3, CAPTURE_JOURNAL_ID);
                ps.setTimestamp(4, Timestamp.from(now));
                ps.setTimestamp(5, Timestamp.from(now));
                ps.executeUpdate();
            }
        }

        // 3) Start stub LedgerGuard for reversal
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/api/v1/journals", exchange -> {
            exchange.getRequestBody().readAllBytes();
            send(exchange, 201, "{\"id\":\"" + UUID.randomUUID() + "\",\"journalEntryId\":\""
                    + CAPTURE_JOURNAL_ID + "\",\"status\":\"PENDING\"}");
        });
        stubServer.createContext("/api/v1/reversal-requests", exchange -> {
            exchange.getRequestBody().readAllBytes();
            REVERSAL_COUNT.incrementAndGet();
            send(exchange, 201, "{\"journalEntryId\":\"" + UUID.randomUUID() + "\"}");
        });
        stubServer.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        stubServer.start();
        stubBaseUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> "upg-admin-token-at-least-32-chars!!!!!!!!!");
        registry.add("payments.processor-secret", () -> "upg-processor-secret-at-least-32-bytes!!!!");
        registry.add("payments.checkout.internal-secret", () -> "upg-checkout-secret-at-least-32-bytes!!!!!");
        registry.add("payments.simulator.shared-secret", () -> "upg-simulator-secret-at-least-32-bytes!!!!");
        registry.add("payments.hookmend.admin-token", () -> "upg-hookmend-admin-at-least-32-chars!!!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "upg-hookmend-ingest-at-least-32-bytes!!!!!");
        registry.add("payments.ledger.base-url", () -> stubBaseUrl);
        registry.add("payments.ledger.jwt-secret", () -> "upg-ledger-jwt-secret-at-least-32-bytes!!!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.ledger-ops.enabled", () -> false);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void upgradesV050CapturedPaymentToV9AndRefundsWithSingleReversalJournal() throws Exception {
        // Spring Boot Flyway migrated from V8 to V9 on top of existing v0.5.0 data
        Integer maxVersion = jdbcTemplate.queryForObject(
                "SELECT MAX(version::int) FROM flyway_schema_history WHERE success = TRUE", Integer.class);
        assertThat(maxVersion).isGreaterThanOrEqualTo(9);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, PAYMENT_ID)).isEqualTo("captured");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_ops WHERE payment_id = ?", Integer.class, PAYMENT_ID)).isZero();

        // Refund the v0.5.0-captured payment cleanly
        mockMvc.perform(post("/v1/payments/" + PAYMENT_ID + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + API_KEY)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "upg-ref-" + UUID.randomUUID()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("refunded"))
                .andExpect(jsonPath("$.ledgerCaptureJournalId").value(CAPTURE_JOURNAL_ID.toString()));

        assertThat(REVERSAL_COUNT.get()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ledger_ops WHERE payment_id = ? AND op_type = 'REFUND'",
                String.class, PAYMENT_ID)).isEqualTo("COMPLETED");
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
