package com.rays.payments;

import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.merchant.AdminAuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AdminAuditLogIT {

    private static final String ADMIN_TOKEN = "it-au-admin-token-at-least-32-characters!!";
    private static final String BAD_TOKEN = "definitely-wrong-secret-token-value-123456";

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
        registry.add("payments.processor-secret", () -> "it-au-processor-secret-at-least-32-bytes!!");
        registry.add("payments.checkout.internal-secret", () -> "it-au-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.simulator.shared-secret", () -> "it-au-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-au-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-au-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.jwt-secret", () -> "it-au-ledger-jwt-secret-at-least-32-bytes!");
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

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AdminAuditLogService auditLogService;

    @Test
    void chainsAdminActionsAndFailedAuthBlocksMutationAndStaysValidUnderConcurrency() throws Exception {
        // Failed admin auth logged without token value
        mockMvc.perform(get("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, BAD_TOKEN))
                .andExpect(status().isUnauthorized());

        MvcResult createRes = mockMvc.perform(post("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Audit Shop\",\"displayName\":\"Audit Display\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        UUID merchantId = UUID.fromString(created.get("merchantId").asString());
        String firstKey = created.get("apiKey").asString();

        MvcResult rotRes = mockMvc.perform(post("/v1/admin/merchants/" + merchantId + "/rotate-key")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        String secondKey = objectMapper.readTree(rotRes.getResponse().getContentAsString()).get("apiKey").asString();

        mockMvc.perform(post("/v1/admin/merchants/" + merchantId + "/disable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/admin/merchants/" + merchantId + "/enable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());

        // List newest first & verify zero secret leakage
        MvcResult auditList = mockMvc.perform(get("/v1/admin/audit?limit=10")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andReturn();
        String listBody = auditList.getResponse().getContentAsString();
        assertThat(listBody)
                .doesNotContain(ADMIN_TOKEN)
                .doesNotContain(BAD_TOKEN)
                .doesNotContain(firstKey)
                .doesNotContain(secondKey)
                .contains("admin.auth_failed")
                .contains("merchant.created")
                .contains("merchant.key_rotated")
                .contains("merchant.disabled")
                .contains("merchant.enabled");

        JsonNode entries = objectMapper.readTree(listBody);
        assertThat(entries.size()).isGreaterThanOrEqualTo(5);
        long firstId = entries.get(0).get("id").asLong();
        mockMvc.perform(get("/v1/admin/audit?limit=2&before=" + firstId)
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // Direct SQL UPDATE and DELETE blocked by append-only trigger
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE admin_audit_log SET action = 'tampered' WHERE id = ?", firstId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM admin_audit_log WHERE id = ?", firstId))
                .isInstanceOf(DataAccessException.class);

        // Concurrent appends keep a valid chain
        int threads = 12;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ex);
                    }
                    auditLogService.record("admin", "concurrent.test", "test", String.valueOf(idx), Map.of("i", idx));
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // Verify entire hash chain
        mockMvc.perform(get("/v1/admin/audit/verify")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    void coalesces200FailedAdminAuthAttemptsIntoSingleAuditRowWithValidChain() throws Exception {
        String burstIp = "10.99.88.77";
        Integer beforeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'admin.auth_failed' AND details->>'clientIp' = ?",
                Integer.class, burstIp);

        for (int i = 0; i < 200; i++) {
            mockMvc.perform(get("/v1/admin/merchants")
                            .with(req -> { req.setRemoteAddr(burstIp); return req; })
                            .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, BAD_TOKEN))
                    .andExpect(status().isUnauthorized());
        }

        // Before flush: zero DB rows written during burst (no advisory lock contention)
        Integer midBurstCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM admin_audit_log WHERE action = 'admin.auth_failed' AND details->>'clientIp' = ?",
                Integer.class, burstIp);
        assertThat(midBurstCount).isEqualTo(beforeCount == null ? 0 : beforeCount);

        // Listing audit flushes pending coalesced failures into exactly ONE row
        mockMvc.perform(get("/v1/admin/audit?limit=10")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT details->>'count' AS cnt, details->>'suppressed' AS sup FROM admin_audit_log WHERE action = 'admin.auth_failed' AND details->>'clientIp' = ?",
                burstIp);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().get("cnt")).isEqualTo("200");
        assertThat(rows.getFirst().get("sup")).isEqualTo("199");

        // Hash chain stays completely valid
        mockMvc.perform(get("/v1/admin/audit/verify")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
    }
}
