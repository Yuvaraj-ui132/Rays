package com.rayspay.payments;

import com.rayspay.payments.auth.AdminTokenFilter;
import com.rayspay.payments.common.RequestIdFilter;
import com.rayspay.payments.domain.IllegalPaymentTransitionException;
import com.rayspay.payments.domain.PaymentEntity;
import com.rayspay.payments.domain.PaymentEventEntity;
import com.rayspay.payments.domain.PaymentEventRepository;
import com.rayspay.payments.domain.PaymentRepository;
import com.rayspay.payments.domain.PaymentStateMachine;
import com.rayspay.payments.domain.PaymentStatus;
import com.rayspay.payments.merchant.ApiKeyEntity;
import com.rayspay.payments.merchant.ApiKeyRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class PaymentsIntegrationIT {

    private static final String TEST_ADMIN_TOKEN = "test-suite-payments-admin-token-32-chars-min";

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
        registry.add("payments.admin-token", () -> TEST_ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "test-suite-processor-secret-at-least-32-bytes!");
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.simulator.shared-secret", () -> "test-suite-simulator-secret-at-least-32-bytes!");
        registry.add("payments.hookmend.admin-token", () -> "test-suite-hookmend-admin-token-32-chars!!");
        registry.add("payments.hookmend.ingest-secret", () -> "test-suite-hookmend-ingest-secret-32-bytes!");
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.ledger.jwt-secret", () -> "test-suite-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private PaymentStateMachine paymentStateMachine;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    @Test
    void flywayTablesAndDatabaseConstraintsEnforced() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public'",
                String.class
        );
        assertThat(tables).contains(
                "merchants",
                "api_keys",
                "payments",
                "payment_events",
                "idempotency_keys",
                "outbox_events"
        );

        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchantId, "Constraint Merchant");

        // amount_paise <= 0 rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, amount_paise, currency, status) VALUES (?, ?, ?, 'INR', 'created')",
                UUID.randomUUID(), merchantId, 0L))
                .isInstanceOf(DataIntegrityViolationException.class);

        // currency != 'INR' rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, amount_paise, currency, status) VALUES (?, ?, ?, 'USD', 'created')",
                UUID.randomUUID(), merchantId, 1000L))
                .isInstanceOf(DataIntegrityViolationException.class);

        // invalid status rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, amount_paise, currency, status) VALUES (?, ?, ?, 'INR', 'pending')",
                UUID.randomUUID(), merchantId, 1000L))
                .isInstanceOf(DataIntegrityViolationException.class);

        // optional merchant_reference: multiple NULLs allowed, duplicate non-NULL rejected
        jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, merchant_reference, amount_paise, currency, status) VALUES (?, ?, NULL, 1000, 'INR', 'created')",
                UUID.randomUUID(), merchantId);
        jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, merchant_reference, amount_paise, currency, status) VALUES (?, ?, NULL, 1000, 'INR', 'created')",
                UUID.randomUUID(), merchantId);
        jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, merchant_reference, amount_paise, currency, status) VALUES (?, ?, 'order-1', 1000, 'INR', 'created')",
                UUID.randomUUID(), merchantId);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, merchant_reference, amount_paise, currency, status) VALUES (?, ?, 'order-1', 1000, 'INR', 'created')",
                UUID.randomUUID(), merchantId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // idempotency_keys unique (merchant_id, key)
        jdbcTemplate.update(
                "INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, expires_at) VALUES (?, ?, 'idem-1', ?, NOW() + INTERVAL '24 hours')",
                UUID.randomUUID(), merchantId, "a".repeat(64));
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, expires_at) VALUES (?, ?, 'idem-1', ?, NOW() + INTERVAL '24 hours')",
                UUID.randomUUID(), merchantId, "b".repeat(64)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void paymentTransitionTriggerAndAppendOnlyEventsTriggerEnforced() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchantId, "Trigger Merchant");

        // All illegal DB status transitions rejected directly at SQL boundary
        Map<String, List<String>> illegalByStart = Map.of(
                "created", List.of("captured", "refunded"),
                "authorized", List.of("created", "refunded"),
                "captured", List.of("created", "authorized", "failed"),
                "failed", List.of("created", "authorized", "captured", "refunded"),
                "refunded", List.of("created", "authorized", "captured", "failed")
        );

        for (var entry : illegalByStart.entrySet()) {
            String start = entry.getKey();
            for (String next : entry.getValue()) {
                UUID pid = UUID.randomUUID();
                jdbcTemplate.update(
                        "INSERT INTO payments (id, merchant_id, amount_paise, currency, status) VALUES (?, ?, 5000, 'INR', ?)",
                        pid, merchantId, start);
                assertThatThrownBy(() -> jdbcTemplate.update("UPDATE payments SET status = ? WHERE id = ?", next, pid))
                        .as("DB trigger must reject %s -> %s", start, next)
                        .isInstanceOf(Exception.class);
            }
        }

        // Allowed transitions via PaymentStateMachine write audit rows atomically
        PaymentEntity payment = paymentRepository.save(new PaymentEntity(
                merchantId, "ref-" + UUID.randomUUID(), 10_000L, "INR", PaymentStatus.CREATED, Instant.now()));
        paymentStateMachine.transition(payment, PaymentStatus.AUTHORIZED, "simulator", "authorized");
        paymentStateMachine.transition(payment, PaymentStatus.CAPTURED, "payments", "captured");
        paymentStateMachine.transition(payment, PaymentStatus.REFUNDED, "payments", "refunded");

        List<PaymentEventEntity> events = paymentEventRepository.findByPaymentIdOrderByCreatedAtAsc(payment.getId());
        assertThat(events).hasSize(3);
        assertThat(events).extracting(PaymentEventEntity::getToStatus)
                .containsExactly(PaymentStatus.AUTHORIZED, PaymentStatus.CAPTURED, PaymentStatus.REFUNDED);

        // Illegal transition in Java service throws typed exception
        assertThatThrownBy(() -> paymentStateMachine.transition(payment, PaymentStatus.CREATED, "bad"))
                .isInstanceOf(IllegalPaymentTransitionException.class);

        // payment_events is append-only (UPDATE and DELETE rejected by DB trigger)
        UUID eventId = events.getFirst().getId();
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE payment_events SET reason = 'tampered' WHERE id = ?", eventId))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM payment_events WHERE id = ?", eventId))
                .isInstanceOf(Exception.class);
    }

    @Test
    void merchantBootstrapApiKeyAuthRevocationAndNoSecretLeakage(CapturedOutput output) throws Exception {
        // Admin endpoint rejects missing or wrong X-Admin-Token with uniform JSON error
        mockMvc.perform(post("/internal/merchants")
                        .header(RequestIdFilter.HEADER_NAME, "req-admin-401")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Unauthorized Merchant"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.requestId").value("req-admin-401"));

        mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, "wrong-admin-token-value-123456")
                        .header(RequestIdFilter.HEADER_NAME, "req-admin-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Unauthorized Merchant"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.requestId").value("req-admin-bad"));

        // Valid X-Admin-Token creates merchant and returns rk_test_ key ONCE
        MvcResult createRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Acme Sandbox Merchant"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().exists(RequestIdFilter.HEADER_NAME))
                .andExpect(jsonPath("$.merchantId").isNotEmpty())
                .andExpect(jsonPath("$.apiKey").isNotEmpty())
                .andReturn();

        JsonNode createdJson = objectMapper.readTree(createRes.getResponse().getContentAsString());
        UUID merchantId = UUID.fromString(createdJson.get("merchantId").asString());
        String apiKey = createdJson.get("apiKey").asString();
        String keyPrefix = createdJson.get("keyPrefix").asString();
        assertThat(apiKey).startsWith("rk_test_");

        // Verify no plaintext key stored anywhere in api_keys table
        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
                "SELECT id, merchant_id, key_prefix, key_hash, revoked_at FROM api_keys WHERE merchant_id = ?",
                merchantId
        );
        assertThat(dbRows).hasSize(1);
        assertThat(dbRows.getFirst().get("key_prefix")).isEqualTo(keyPrefix);
        assertThat(dbRows.getFirst().get("key_hash").toString()).hasSize(64).isNotEqualTo(apiKey);
        assertThat(dbRows.getFirst().values().toString()).doesNotContain(apiKey);

        // Authenticated /v1/** request succeeds and sets merchantId
        mockMvc.perform(get("/v1/_test/whoami")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantId").value(merchantId.toString()));

        // Missing, malformed, non-rk_test_, unknown, and revoked keys all return identical 401 payload
        String unknownKey = "rk_test_" + "A".repeat(43);
        MvcResult unknownRes = mockMvc.perform(get("/v1/_test/whoami")
                        .header(RequestIdFilter.HEADER_NAME, "req-enum-check")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + unknownKey))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.requestId").value("req-enum-check"))
                .andReturn();

        mockMvc.perform(get("/v1/_test/whoami"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/v1/_test/whoami")
                        .header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/v1/_test/whoami")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer wrong_prefix_" + "A".repeat(43)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // Revoke key and confirm byte-for-byte identical 401 body to unknown key for same requestId
        ApiKeyEntity keyEntity = apiKeyRepository.findByKeyPrefix(keyPrefix).orElseThrow();
        keyEntity.setRevokedAt(Instant.now());
        apiKeyRepository.save(keyEntity);

        MvcResult revokedRes = mockMvc.perform(get("/v1/_test/whoami")
                        .header(RequestIdFilter.HEADER_NAME, "req-enum-check")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertThat(revokedRes.getResponse().getContentAsString())
                .isEqualTo(unknownRes.getResponse().getContentAsString());

        // Confirm neither plaintext API key nor admin token was ever logged
        String logs = output.getAll();
        assertThat(logs).doesNotContain(apiKey);
        assertThat(logs).doesNotContain(TEST_ADMIN_TOKEN);
    }

    @Test
    void actuatorExposesOnlyHealth() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/actuator/env"))
                .andExpect(status().isNotFound());
    }
}
