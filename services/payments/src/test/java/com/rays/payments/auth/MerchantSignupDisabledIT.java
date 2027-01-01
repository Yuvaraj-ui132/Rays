package com.rays.payments.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies public signup is OFF by default ({@code payments.auth.signup-enabled} not overridden),
 * while login still works for existing accounts.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MerchantSignupDisabledIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> "test-suite-signup-off-admin-token-32-chars!!");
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
        registry.add("payments.auth.bcrypt-strength", () -> 10);
        // Deliberately DO NOT set payments.auth.signup-enabled to prove default is false.
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void publicSignupIsDisabledByDefaultButExistingLoginWorks() throws Exception {
        mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessName\":\"Blocked Biz\",\"email\":\"blocked@example.com\",\"password\":\"valid-password-123\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SIGNUP_DISABLED"));

        // Seed an existing merchant user directly and verify login still works
        UUID merchantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String email = "existing-" + UUID.randomUUID() + "@example.com";
        String password = "existing-password-123";
        String hash = new BCryptPasswordEncoder(10).encode(password);
        Instant now = Instant.now();
        jdbcTemplate.update("INSERT INTO merchants (id, name, created_at) VALUES (?, ?, ?)",
                merchantId, "Existing Corp", Timestamp.from(now));
        jdbcTemplate.update(
                "INSERT INTO merchant_users (id, merchant_id, email, email_norm, password_hash, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                userId, merchantId, email, email.toLowerCase(), hash, Timestamp.from(now), Timestamp.from(now));

        mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantId").value(merchantId.toString()))
                .andExpect(jsonPath("$.sessionToken").isString());
    }
}
