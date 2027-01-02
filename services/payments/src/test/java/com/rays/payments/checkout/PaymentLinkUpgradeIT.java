package com.rays.payments.checkout;

import com.rays.payments.auth.ApiKeyGenerator;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Upgrade test: migrates PostgreSQL strictly to V11 (v0.7.0 schema), seeds an existing merchant,
 * API key, payment, and checkout session, lets Spring Boot upgrade to V12, and verifies existing
 * rows remain intact while payment links work.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class PaymentLinkUpgradeIT {

    private static final UUID EXISTING_MERCHANT_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID EXISTING_PAYMENT_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID EXISTING_SESSION_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final ApiKeyGenerator.GeneratedApiKey GENERATED_KEY = new ApiKeyGenerator().generate();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @BeforeAll
    static void seedV11Database() throws Exception {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target("11")
                .load()
                .migrate();

        Instant now = Instant.now();
        try (var conn = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            try (var ps = conn.prepareStatement("INSERT INTO merchants (id, name, created_at) VALUES (?, ?, ?)")) {
                ps.setObject(1, EXISTING_MERCHANT_ID);
                ps.setString(2, "Pre-V12 Merchant");
                ps.setTimestamp(3, Timestamp.from(now));
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement(
                    "INSERT INTO api_keys (id, merchant_id, key_prefix, key_hash, created_at) VALUES (?, ?, ?, ?, ?)")) {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, EXISTING_MERCHANT_ID);
                ps.setString(3, GENERATED_KEY.keyPrefix());
                ps.setString(4, GENERATED_KEY.keyHash());
                ps.setTimestamp(5, Timestamp.from(now));
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement(
                    """
                    INSERT INTO payments (
                        id, merchant_id, amount_paise, currency, status, fee_payer, customer_fee_paise,
                        capture_mode, version, created_at, updated_at
                    )
                    VALUES (?, ?, 7500, 'INR', 'captured', 'merchant', 0, 'automatic', 0, ?, ?)
                    """)) {
                ps.setObject(1, EXISTING_PAYMENT_ID);
                ps.setObject(2, EXISTING_MERCHANT_ID);
                ps.setTimestamp(3, Timestamp.from(now));
                ps.setTimestamp(4, Timestamp.from(now));
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement(
                    """
                    INSERT INTO checkout_sessions (
                        id, merchant_id, amount_paise, currency, status, token_hash, expires_at,
                        payment_id, fee_payer, created_at, updated_at
                    )
                    VALUES (?, ?, 7500, 'INR', 'completed', ?, ?, ?, 'merchant', ?, ?)
                    """)) {
                ps.setObject(1, EXISTING_SESSION_ID);
                ps.setObject(2, EXISTING_MERCHANT_ID);
                ps.setString(3, CheckoutTokenGenerator.hashToken(CheckoutTokenGenerator.generateToken()));
                ps.setTimestamp(4, Timestamp.from(now.plusSeconds(1800)));
                ps.setObject(5, EXISTING_PAYMENT_ID);
                ps.setTimestamp(6, Timestamp.from(now));
                ps.setTimestamp(7, Timestamp.from(now));
                ps.executeUpdate();
            }
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> "test-suite-v12-upgrade-admin-token-32-chars!");
        registry.add("payments.processor-secret", () -> "test-suite-processor-secret-at-least-32-bytes!");
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.simulator.shared-secret", () -> "test-suite-simulator-secret-at-least-32-bytes!");
        registry.add("payments.hookmend.admin-token", () -> "test-suite-hookmend-admin-token-32-chars!!");
        registry.add("payments.hookmend.ingest-secret", () -> "test-suite-hookmend-ingest-secret-32-bytes!");
        registry.add("payments.ledger.jwt-secret", () -> "test-suite-ledger-jwt-secret-at-least-32-bytes!");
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
    void upgradesCleanlyFromV11ToV12PreservingExistingRows() throws Exception {
        Integer latest = jdbcTemplate.queryForObject(
                "SELECT MAX(version::int) FROM flyway_schema_history WHERE success = true", Integer.class);
        assertThat(latest).isGreaterThanOrEqualTo(12);

        UUID existingLinkId = jdbcTemplate.queryForObject(
                "SELECT payment_link_id FROM checkout_sessions WHERE id = ?", UUID.class, EXISTING_SESSION_ID);
        assertThat(existingLinkId).isNull();

        mockMvc.perform(get("/v1/payments/" + EXISTING_PAYMENT_ID)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + GENERATED_KEY.plaintextKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("captured"));

        mockMvc.perform(post("/v1/payment-links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + GENERATED_KEY.plaintextKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":9900,\"description\":\"Post-upgrade link\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.public_id").isString());
    }
}
