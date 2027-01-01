package com.rays.payments.auth;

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
 * Upgrade test: migrates PostgreSQL strictly to V10 (v0.6.2 schema), seeds an existing merchant,
 * API key, and payment, lets Spring Boot upgrade to V11, and proves existing API key auth and
 * payments remain intact while new merchant signup/login works.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MerchantAuthUpgradeFromV062IT {

    private static final UUID EXISTING_MERCHANT_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID EXISTING_PAYMENT_ID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final ApiKeyGenerator.GeneratedApiKey GENERATED_KEY = new ApiKeyGenerator().generate();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @BeforeAll
    static void seedV062Database() throws Exception {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target("10")
                .load()
                .migrate();

        Instant now = Instant.now();
        try (var conn = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            try (var ps = conn.prepareStatement("INSERT INTO merchants (id, name, created_at) VALUES (?, ?, ?)")) {
                ps.setObject(1, EXISTING_MERCHANT_ID);
                ps.setString(2, "Pre-V11 Merchant");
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
                    VALUES (?, ?, 5000, 'INR', 'created', 'merchant', 0, 'manual', 0, ?, ?)
                    """)) {
                ps.setObject(1, EXISTING_PAYMENT_ID);
                ps.setObject(2, EXISTING_MERCHANT_ID);
                ps.setTimestamp(3, Timestamp.from(now));
                ps.setTimestamp(4, Timestamp.from(now));
                ps.executeUpdate();
            }
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> "test-suite-v11-upgrade-admin-token-32-chars!");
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
        registry.add("payments.auth.signup-enabled", () -> true);
        registry.add("payments.auth.bcrypt-strength", () -> 10);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void upgradeFromV10PreservesExistingMerchantAndEnablesNewAuth() throws Exception {
        Integer usersCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchant_users", Integer.class);
        assertThat(usersCount).isZero();

        // Existing merchant API key still reads its pre-V11 payment
        mockMvc.perform(get("/v1/payments/" + EXISTING_PAYMENT_ID)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + GENERATED_KEY.plaintextKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(EXISTING_PAYMENT_ID.toString()))
                .andExpect(jsonPath("$.amountPaise").value(5000));

        // Existing merchant works on /v1/auth/me via API key
        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + GENERATED_KEY.plaintextKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantId").value(EXISTING_MERCHANT_ID.toString()))
                .andExpect(jsonPath("$.authType").value("api_key"));

        // New merchant signup works after V11 migration
        mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessName\":\"Post-V11 Store\",\"email\":\"postv11@example.com\",\"password\":\"new-secure-password-123\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.businessName").value("Post-V11 Store"))
                .andExpect(jsonPath("$.sessionToken").isString());
    }
}
