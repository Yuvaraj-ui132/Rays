package com.rays.payments.auth;

import com.rays.payments.api.PaymentController;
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

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class MerchantAuthIT {

    private static final String TEST_ADMIN_TOKEN = "test-suite-merchant-auth-admin-token-32-chars";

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
        registry.add("payments.ledger.jwt-secret", () -> "test-suite-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.ledger-ops.enabled", () -> false);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.auth.signup-enabled", () -> true);
        registry.add("payments.auth.bcrypt-strength", () -> 10);
        registry.add("payments.auth.signup-ip-per-minute", () -> 100);
        registry.add("payments.auth.login-ip-per-minute", () -> 100);
        registry.add("payments.auth.login-email-per-minute", () -> 100);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void signupHashesPasswordAndTokenAndEnforcesDuplicateEmailAndPasswordBounds(CapturedOutput output) throws Exception {
        String email = "Owner-" + UUID.randomUUID() + "@Example.com";
        String password = "correct-horse-battery-staple-42";

        MvcResult signupResult = mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "businessName", "Alpha Store",
                                "email", email,
                                "password", password
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.businessName").value("Alpha Store"))
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.sessionToken").isString())
                .andExpect(jsonPath("$.expiresAt").isString())
                .andReturn();

        JsonNode signupJson = objectMapper.readTree(signupResult.getResponse().getContentAsString());
        UUID merchantId = UUID.fromString(signupJson.get("merchantId").asString());
        String token = signupJson.get("sessionToken").asString();
        assertThat(token).startsWith("rs_test_");

        // DB stores only bcrypt hash and SHA-256 session token hash
        String storedPwHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM merchant_users WHERE merchant_id = ?", String.class, merchantId);
        assertThat(storedPwHash).startsWith("$2");
        assertThat(storedPwHash).doesNotContain(password);

        String storedTokenHash = jdbcTemplate.queryForObject(
                "SELECT token_hash FROM merchant_sessions WHERE merchant_id = ?", String.class, merchantId);
        assertThat(storedTokenHash).isEqualTo(SessionTokenGenerator.sha256Hex(token));
        assertThat(storedTokenHash).isNotEqualTo(token);

        // Case-insensitive duplicate email rejected with 409
        mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "businessName", "Duplicate Corp",
                                "email", "  " + email.toLowerCase() + "  ",
                                "password", "another-valid-password-99"
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_ALREADY_EXISTS"));

        // Short password (< 10 bytes) rejected
        mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "businessName", "Short Pw",
                                "email", "short-" + UUID.randomUUID() + "@example.com",
                                "password", "short9"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Over 72-byte password rejected (avoids silent bcrypt truncation)
        mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "businessName", "Long Pw",
                                "email", "long-" + UUID.randomUUID() + "@example.com",
                                "password", "a".repeat(73)
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Never log plaintext password or session token
        assertThat(output.getAll()).doesNotContain(password);
        assertThat(output.getAll()).doesNotContain(token);
    }

    @Test
    void loginReturnsIdenticalErrorForUnknownEmailAndWrongPasswordAndSupportsMe() throws Exception {
        String email = "login-" + UUID.randomUUID() + "@example.com";
        String password = "secure-test-password-123";
        signup("Login Biz", email, password);

        MvcResult wrongEmail = mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "email", "missing-" + UUID.randomUUID() + "@example.com",
                                "password", password
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andExpect(jsonPath("$.message").value("Invalid email or password"))
                .andReturn();

        MvcResult wrongPassword = mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "email", email.toUpperCase(),
                                "password", "totally-wrong-password"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andExpect(jsonPath("$.message").value("Invalid email or password"))
                .andReturn();

        JsonNode errA = objectMapper.readTree(wrongEmail.getResponse().getContentAsString());
        JsonNode errB = objectMapper.readTree(wrongPassword.getResponse().getContentAsString());
        assertThat(errA.get("code").asString()).isEqualTo(errB.get("code").asString());
        assertThat(errA.get("message").asString()).isEqualTo(errB.get("message").asString());

        // Successful case-insensitive login
        MvcResult ok = mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "email", "  " + email.toUpperCase() + " ",
                                "password", password
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionToken").isString())
                .andReturn();
        String sessionToken = objectMapper.readTree(ok.getResponse().getContentAsString()).get("sessionToken").asString();

        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.authType").value("session"))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.expiresAt").isString());
    }

    @Test
    void enforcesMerchantIsolationExpiredRevokedAndLogoutRules() throws Exception {
        JsonNode merchantA = signup("Merchant A", "a-" + UUID.randomUUID() + "@example.com", "password-alpha-123");
        JsonNode merchantB = signup("Merchant B", "b-" + UUID.randomUUID() + "@example.com", "password-beta-456");
        String tokenA = merchantA.get("sessionToken").asString();
        String tokenB = merchantB.get("sessionToken").asString();

        // Merchant A creates a payment using its session token
        MvcResult created = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "sess-pay-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":1500,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String paymentId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asString();

        // Merchant A can read its own payment
        mockMvc.perform(get("/v1/payments/" + paymentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentId));

        // Merchant B CANNOT read Merchant A's payment
        mockMvc.perform(get("/v1/payments/" + paymentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isNotFound());

        // Logout revokes Merchant A's session
        mockMvc.perform(post("/v1/auth/logout")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revoked").value(true));

        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v1/payments/" + paymentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isUnauthorized());

        // Expired session rejected
        String prefixB = SessionTokenGenerator.extractLookupPrefix(tokenB);
        jdbcTemplate.update(
                "UPDATE merchant_sessions SET expires_at = ? WHERE token_prefix = ?",
                Timestamp.from(Instant.now().minus(5, ChronoUnit.MINUTES)),
                prefixB
        );
        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void disablingMerchantRevokesSessionsAndAdminApiKeyFlowsRemainIntact() throws Exception {
        String email = "disable-" + UUID.randomUUID() + "@example.com";
        String password = "disable-me-password-123";
        JsonNode signup = signup("Disable Corp", email, password);
        String merchantId = signup.get("merchantId").asString();
        String token = signup.get("sessionToken").asString();

        // Admin disables merchant -> revokes active sessions
        mockMvc.perform(post("/v1/admin/merchants/" + merchantId + "/disable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("disabled"));

        Integer activeSessions = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM merchant_sessions WHERE merchant_id = ?::uuid AND revoked_at IS NULL",
                Integer.class,
                merchantId
        );
        assertThat(activeSessions).isZero();

        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());

        // Login fails with identical INVALID_CREDENTIALS while disabled
        mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("email", email, "password", password))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andExpect(jsonPath("$.message").value("Invalid email or password"));

        // Re-enabling merchant does NOT resurrect old revoked session
        mockMvc.perform(post("/v1/admin/merchants/" + merchantId + "/enable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"));
        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());

        // Fresh login after re-enable works
        mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionToken").isString());

        // Existing admin create merchant + API key flow still works; API key cannot call /v1/auth/logout
        MvcResult adminCreate = mockMvc.perform(post("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Legacy API Merchant\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String apiKey = objectMapper.readTree(adminCreate.getResponse().getContentAsString()).get("apiKey").asString();

        mockMvc.perform(get("/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authType").value("api_key"))
                .andExpect(jsonPath("$.name").value("Legacy API Merchant"));

        mockMvc.perform(post("/v1/auth/logout")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isUnauthorized());
    }

    private JsonNode signup(String businessName, String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "businessName", businessName,
                                "email", email,
                                "password", password
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
