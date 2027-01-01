package com.rays.payments.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MerchantAuthRateLimitIT {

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
        registry.add("payments.admin-token", () -> "test-suite-auth-rl-admin-token-32-chars!!!!");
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
        registry.add("payments.auth.signup-enabled", () -> true);
        registry.add("payments.auth.bcrypt-strength", () -> 10);
        registry.add("payments.auth.signup-ip-per-minute", () -> 2);
        registry.add("payments.auth.login-ip-per-minute", () -> 3);
        registry.add("payments.auth.login-email-per-minute", () -> 2);
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    void rateLimitsSignupByIpAndLoginByEmailAndIp() throws Exception {
        // Signup IP limit = 2
        for (int i = 1; i <= 2; i++) {
            mockMvc.perform(post("/v1/auth/signup")
                            .with(req -> {
                                req.setRemoteAddr("10.0.0.10");
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"businessName\":\"RL Biz " + i + "\",\"email\":\"rl" + i + "@example.com\",\"password\":\"valid-password-123\"}"))
                    .andExpect(status().isCreated());
        }
        mockMvc.perform(post("/v1/auth/signup")
                        .with(req -> {
                            req.setRemoteAddr("10.0.0.10");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessName\":\"RL Biz 3\",\"email\":\"rl3@example.com\",\"password\":\"valid-password-123\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Login email limit = 2 (across different IPs)
        String targetEmail = "victim@example.com";
        for (int i = 1; i <= 2; i++) {
            String ip = "10.0.1." + i;
            mockMvc.perform(post("/v1/auth/login")
                            .with(req -> {
                                req.setRemoteAddr(ip);
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"" + (i == 1 ? targetEmail : targetEmail.toUpperCase()) + "\",\"password\":\"wrong-pass\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/v1/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("10.0.1.3");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + targetEmail + "\",\"password\":\"wrong-pass\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Login IP limit = 3 (distinct emails from one IP)
        for (int i = 1; i <= 3; i++) {
            mockMvc.perform(post("/v1/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("10.0.2.50");
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"spray" + i + "@example.com\",\"password\":\"wrong-pass\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/v1/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("10.0.2.50");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"spray4@example.com\",\"password\":\"wrong-pass\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }
}
