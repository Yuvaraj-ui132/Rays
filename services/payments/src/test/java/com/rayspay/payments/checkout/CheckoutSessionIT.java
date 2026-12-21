package com.rayspay.payments.checkout;

import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.AdminTokenFilter;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CheckoutSessionIT {

    private static final String ADMIN_TOKEN = "it-co-admin-token-at-least-32-characters!!";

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
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "it-co-processor-secret-at-least-32-bytes!!");
        registry.add("payments.checkout.internal-secret", () -> "it-co-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.checkout.base-url", () -> "http://127.0.0.1:3002");
        registry.add("payments.simulator.shared-secret", () -> "it-co-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-co-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-co-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.jwt-secret", () -> "it-co-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private String createMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Checkout Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("apiKey").asString();
    }

    @Test
    void createsSessionStoresOnlyTokenHashReplaysAndIsolatesMerchants() throws Exception {
        String keyA = createMerchant();
        String keyB = createMerchant();

        String idemKey = "co-create-" + UUID.randomUUID();
        String body = """
                {
                  "amount": 10000,
                  "currency": "INR",
                  "success_url": "https://merchant.example/ok",
                  "cancel_url": "https://merchant.example/cancel",
                  "client_reference": "order-101",
                  "fee_payer": "customer"
                }
                """;

        MvcResult created = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + keyA)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("open"))
                .andExpect(jsonPath("$.amount").value(10000))
                .andExpect(jsonPath("$.fee_payer").value("customer"))
                .andReturn();

        JsonNode json = objectMapper.readTree(created.getResponse().getContentAsString());
        UUID sessionId = UUID.fromString(json.get("id").asString());
        String url = json.get("url").asString();
        assertThat(url).startsWith("http://127.0.0.1:3002/c/");
        String token = url.substring(url.lastIndexOf('/') + 1);
        assertThat(token).matches("^[A-Za-z0-9_-]{43}$");

        String storedHash = jdbcTemplate.queryForObject(
                "SELECT token_hash FROM checkout_sessions WHERE id = ?", String.class, sessionId);
        assertThat(storedHash).isNotEqualTo(token).hasSize(64);

        // Idempotent replay returns same body
        mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + keyA)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andExpect(jsonPath("$.id").value(sessionId.toString()));

        // Merchant A can read; merchant B gets 404 (IDOR protection)
        MvcResult getA = mockMvc.perform(get("/v1/checkout/sessions/" + sessionId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + keyA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("open"))
                .andReturn();
        assertThat(objectMapper.readTree(getA.getResponse().getContentAsString()).path("payment_id").isNull()).isTrue();

        mockMvc.perform(get("/v1/checkout/sessions/" + sessionId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + keyB))
                .andExpect(status().isNotFound());
    }

    @Test
    void validatesAmountUrlsAndRejectsCardLikeData() throws Exception {
        String key = createMerchant();

        // Amount below 100 paise -> 400
        mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":99,\"currency\":\"INR\"}"))
                .andExpect(status().isBadRequest());

        // URL with userinfo -> 400
        mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"currency\":\"INR\",\"success_url\":\"https://u:p@example.com/ok\"}"))
                .andExpect(status().isBadRequest());

        // Non-http URL -> 400
        mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"currency\":\"INR\",\"cancel_url\":\"upi://pay?pa=a@b\"}"))
                .andExpect(status().isBadRequest());

        // Real card-like number -> 422
        mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"currency\":\"INR\",\"client_reference\":\"4532015112830366\"}"))
                .andExpect(status().isUnprocessableEntity());
    }
}
