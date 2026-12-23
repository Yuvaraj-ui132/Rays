package com.rayspay.payments;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Testcontainers
class MigrationV5IT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-pw");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> "it-v5-admin-token-at-least-32-characters!!");
        registry.add("payments.processor-secret", () -> "it-v5-processor-secret-at-least-32-bytes!!");
        registry.add("payments.checkout.internal-secret", () -> "it-v5-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.simulator.shared-secret", () -> "it-v5-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-v5-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-v5-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.jwt-secret", () -> "it-v5-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void v5DefaultsAndConstraintsWorkAsExpected() {
        UUID merchantId = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        Instant now = Instant.now();

        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, created_at) VALUES (?, ?, ?)",
                merchantId, "V5 Merchant", Timestamp.from(now));

        jdbcTemplate.update(
                """
                INSERT INTO payments (id, merchant_id, amount_paise, currency, status, version, created_at, updated_at)
                VALUES (?, ?, 1000, 'INR', 'created', 0, ?, ?)
                """,
                paymentId, merchantId, Timestamp.from(now), Timestamp.from(now));

        var pRow = jdbcTemplate.queryForMap(
                "SELECT fee_payer, customer_fee_paise, capture_mode FROM payments WHERE id = ?", paymentId);
        assertThat(pRow.get("fee_payer")).isEqualTo("merchant");
        assertThat(pRow.get("customer_fee_paise")).isEqualTo(0L);
        assertThat(pRow.get("capture_mode")).isEqualTo("manual");

        UUID sessionId = UUID.randomUUID();
        String tokenHash = "a".repeat(64);
        jdbcTemplate.update(
                """
                INSERT INTO checkout_sessions (id, merchant_id, amount_paise, currency, status, token_hash, expires_at, fee_payer, created_at, updated_at)
                VALUES (?, ?, 10000, 'INR', 'open', ?, ?, 'customer', ?, ?)
                """,
                sessionId, merchantId, tokenHash, Timestamp.from(now.plusSeconds(1800)),
                Timestamp.from(now), Timestamp.from(now));

        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO checkout_sessions (id, merchant_id, amount_paise, currency, status, token_hash, expires_at, fee_payer, created_at, updated_at)
                VALUES (?, ?, 10000, 'INR', 'invalid', ?, ?, 'merchant', ?, ?)
                """,
                UUID.randomUUID(), merchantId, "b".repeat(64), Timestamp.from(now.plusSeconds(1800)),
                Timestamp.from(now), Timestamp.from(now)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO checkout_sessions (id, merchant_id, amount_paise, currency, status, token_hash, expires_at, fee_payer, created_at, updated_at)
                VALUES (?, ?, 10000, 'INR', 'open', ?, ?, 'nobody', ?, ?)
                """,
                UUID.randomUUID(), merchantId, "c".repeat(64), Timestamp.from(now.plusSeconds(1800)),
                Timestamp.from(now), Timestamp.from(now)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO checkout_sessions (id, merchant_id, amount_paise, currency, status, token_hash, expires_at, fee_payer, created_at, updated_at)
                VALUES (?, ?, 10000, 'INR', 'open', ?, ?, 'merchant', ?, ?)
                """,
                UUID.randomUUID(), merchantId, tokenHash, Timestamp.from(now.plusSeconds(1800)),
                Timestamp.from(now), Timestamp.from(now)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
