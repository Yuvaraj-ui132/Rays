package com.rayspay.payments;

import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.AdminTokenFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MultiMerchantIsolationIT {

    private static final String ADMIN_TOKEN = "it-mm-admin-token-at-least-32-characters!!";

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
        registry.add("payments.processor-secret", () -> "it-mm-processor-secret-at-least-32-bytes!!");
        registry.add("payments.checkout.internal-secret", () -> "it-mm-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.simulator.shared-secret", () -> "it-mm-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-mm-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-mm-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.jwt-secret", () -> "it-mm-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private record Merchant(UUID id, String apiKey) {
    }

    private Merchant createAdminMerchant(String name, String displayName) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"displayName\":\"" + displayName + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.displayName").value(displayName))
                .andExpect(jsonPath("$.status").value("active"))
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new Merchant(
                UUID.fromString(json.get("merchantId").asString()),
                json.get("apiKey").asString()
        );
    }

    @Test
    void enforcesMerchantIsolationKeyRotationAndDisableEnable() throws Exception {
        Merchant a = createAdminMerchant("Merchant A", "Shop A");
        Merchant b = createAdminMerchant("Merchant B", "Shop B");

        // Admin list shows both merchants and never exposes apiKey or keyHash
        MvcResult listRes = mockMvc.perform(get("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(listRes.getResponse().getContentAsString())
                .doesNotContain(a.apiKey())
                .doesNotContain(b.apiKey())
                .contains("Shop A")
                .contains("Shop B");

        // Merchant key cannot access /v1/admin/*
        mockMvc.perform(get("/v1/admin/merchants")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + a.apiKey()))
                .andExpect(status().isUnauthorized());

        // Merchant A creates payment & checkout session
        MvcResult pRes = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + a.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "iso-p-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":5000,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID paymentA = UUID.fromString(objectMapper.readTree(pRes.getResponse().getContentAsString()).get("id").asString());

        MvcResult coRes = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + a.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID sessionA = UUID.fromString(objectMapper.readTree(coRes.getResponse().getContentAsString()).get("id").asString());

        // Merchant B cannot read, capture, refund, or list Merchant A's objects
        mockMvc.perform(get("/v1/payments/" + paymentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.apiKey()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/payments/" + paymentA + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "iso-cap-" + UUID.randomUUID()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/payments/" + paymentA + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "iso-ref-" + UUID.randomUUID()))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/checkout/sessions/" + sessionA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.apiKey()))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        // Rotate Merchant A's key -> old key revoked immediately, new key works
        MvcResult rotRes = mockMvc.perform(post("/v1/admin/merchants/" + a.id() + "/rotate-key")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        String newKeyA = objectMapper.readTree(rotRes.getResponse().getContentAsString()).get("apiKey").asString();
        assertThat(newKeyA).isNotEqualTo(a.apiKey());

        mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + a.apiKey()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + newKeyA))
                .andExpect(status().isOk());

        // Disable Merchant A -> exact same 401 code/message as unknown key
        MvcResult unknownRes = mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer rk_test_unknown_key_value_that_does_not_exist_123456"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        mockMvc.perform(post("/v1/admin/merchants/" + a.id() + "/disable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("disabled"));
        MvcResult disabledRes = mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + newKeyA))
                .andExpect(status().isUnauthorized())
                .andReturn();

        JsonNode unknownJson = objectMapper.readTree(unknownRes.getResponse().getContentAsString());
        JsonNode disabledJson = objectMapper.readTree(disabledRes.getResponse().getContentAsString());
        assertThat(disabledJson.get("code").asString()).isEqualTo(unknownJson.get("code").asString());
        assertThat(disabledJson.get("message").asString()).isEqualTo(unknownJson.get("message").asString());

        // Re-enable Merchant A -> access restored
        mockMvc.perform(post("/v1/admin/merchants/" + a.id() + "/enable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"));
        mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + newKeyA))
                .andExpect(status().isOk());
    }
}
