package com.rays.payments;

import com.rays.payments.auth.AdminTokenFilter;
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
import tools.jackson.databind.ObjectMapper;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RateLimitIntegrationIT {

    private static final String TEST_ADMIN_TOKEN = "test-suite-rate-limit-admin-token-32-chars!!";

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
        registry.add("payments.rate-limit.ip-per-minute", () -> 4);
        registry.add("payments.rate-limit.key-per-minute", () -> 2);
        registry.add("payments.rate-limit.callback-per-minute", () -> 5);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void enforcesPerKeyLimitAndPerIpLimitBeforeAuthWithRetryAfter() throws Exception {
        MvcResult createRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Rate Limit Merchant\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String apiKey = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("apiKey").asString();

        // Key limit = 2 per minute (same IP)
        mockMvc.perform(get("/v1/payments")
                        .with(req -> { req.setRemoteAddr("10.10.0.1"); return req; })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isOk());
        mockMvc.perform(get("/v1/payments")
                        .with(req -> { req.setRemoteAddr("10.10.0.1"); return req; })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isOk());
        mockMvc.perform(get("/v1/payments")
                        .with(req -> { req.setRemoteAddr("10.10.0.1"); return req; })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // IP limit = 4 per minute, enforced BEFORE authentication on /v1/**
        for (int i = 0; i < 4; i++) {
            mockMvc.perform(get("/v1/payments")
                            .with(req -> { req.setRemoteAddr("10.20.0.9"); return req; }))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(get("/v1/payments")
                        .with(req -> { req.setRemoteAddr("10.20.0.9"); return req; }))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void enforcesSeparateCallbackRateLimitOnProcessorAndCheckoutInternalPaths() throws Exception {
        // Callback limit = 5 per minute (separate from /v1/** IP limit = 4)
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/internal/processor-events")
                            .with(req -> { req.setRemoteAddr("10.30.0.1"); return req; })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/internal/processor-events")
                        .with(req -> { req.setRemoteAddr("10.30.0.1"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Separate IP hitting /internal/checkout/lookup also limited cleanly after 5
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/internal/checkout/lookup")
                            .with(req -> { req.setRemoteAddr("10.30.0.2"); return req; })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/internal/checkout/lookup")
                        .with(req -> { req.setRemoteAddr("10.30.0.2"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Different IP is unaffected (simulating normal e2e volume below ceiling)
        mockMvc.perform(post("/internal/checkout/lookup")
                        .with(req -> { req.setRemoteAddr("10.30.0.3"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }
}
