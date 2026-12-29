package com.rays.payments.ledger;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.processor.ProcessorEventController;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves LedgerOpWorker renews leases for remaining items in a slow full batch
 * (3 items x 350ms = 1050ms > 600ms lease) so a second worker cannot steal rows.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class LedgerOpSlowBatchIT {

    private static final String ADMIN_TOKEN = "losb-admin-token-at-least-32-chars!!!!!!!!";
    private static final String PROC_SECRET = "losb-processor-secret-at-least-32-bytes!!!";
    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();
    private static final AtomicLong STUB_DELAY_MS = new AtomicLong(0L);
    private static final Map<String, UUID> ACCOUNT_BY_CODE = new ConcurrentHashMap<>();
    private static final List<String> POSTED_REFS = Collections.synchronizedList(new ArrayList<>());

    private static HttpServer stubServer;
    private static String stubBaseUrl;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @BeforeAll
    static void startStub() throws IOException {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/api/v1/accounts", exchange -> {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            String code = STUB_MAPPER.readTree(raw).path("code").asString();
            UUID id = ACCOUNT_BY_CODE.computeIfAbsent(code, c -> UUID.randomUUID());
            send(exchange, 201, "{\"id\":\"" + id + "\",\"code\":\"" + code
                    + "\",\"accountType\":\"ASSET\",\"currency\":\"INR\",\"balancePaise\":0}");
        });
        stubServer.createContext("/api/v1/journals", exchange -> {
            long delay = STUB_DELAY_MS.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] raw = exchange.getRequestBody().readAllBytes();
            String ref = STUB_MAPPER.readTree(raw).path("referenceId").asString();
            POSTED_REFS.add(ref);
            send(exchange, 201, "{\"journalEntryId\":\"" + UUID.randomUUID() + "\"}");
        });
        stubServer.setExecutor(Executors.newCachedThreadPool());
        stubServer.start();
        stubBaseUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> PROC_SECRET);
        registry.add("payments.checkout.internal-secret", () -> "losb-checkout-secret-at-least-32-bytes!!!!");
        registry.add("payments.simulator.shared-secret", () -> "losb-simulator-secret-at-least-32-bytes!!!");
        registry.add("payments.hookmend.admin-token", () -> "losb-hookmend-admin-at-least-32-chars!!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "losb-hookmend-ingest-at-least-32-bytes!!!!");
        registry.add("payments.ledger.base-url", () -> stubBaseUrl);
        registry.add("payments.ledger.jwt-secret", () -> "losb-ledger-jwt-secret-at-least-32-bytes!!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.ledger.read-timeout-ms", () -> 2000);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.ledger-ops.enabled", () -> false);
        registry.add("payments.ledger-ops.batch-size", () -> 3);
        registry.add("payments.ledger-ops.lease-ms", () -> 600);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.rate-limit.callback-per-minute", () -> 5000);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private LedgerAccountManager ledgerAccountManager;

    @Autowired
    private LedgerOpWorker ledgerOpWorker;

    @Test
    void twoWorkersSlowFullBatchDoesNotStealLeasedLedgerOps() throws Exception {
        MvcResult mRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"LOSB Merchant\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode mJson = objectMapper.readTree(mRes.getResponse().getContentAsString());
        UUID merchantId = UUID.fromString(mJson.get("merchantId").asString());
        String apiKey = mJson.get("apiKey").asString();

        // Pre-resolve accounts so each op executes only 1 slow POST /journals (350ms).
        ledgerAccountManager.getOrEnsureGlobalAccounts();
        ledgerAccountManager.ensureMerchantAccount(merchantId);

        for (int i = 0; i < 3; i++) {
            MvcResult pRes = mockMvc.perform(post("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "p-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"amountPaise\":" + (3000L + i) + ",\"currency\":\"INR\"}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            UUID payId = UUID.fromString(objectMapper.readTree(pRes.getResponse().getContentAsString()).get("id").asString());
            jdbcTemplate.update("UPDATE payments SET capture_mode = 'automatic' WHERE id = ?", payId);

            UUID evId = UUID.randomUUID();
            byte[] body = objectMapper.writeValueAsBytes(Map.of(
                    "eventId", evId.toString(),
                    "paymentId", payId.toString(),
                    "type", "authorization_succeeded"));
            String ts = String.valueOf(Instant.now().getEpochSecond());
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(PROC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((ts + "." + evId + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            String sig = HexFormat.of().formatHex(mac.doFinal());
            mockMvc.perform(post("/internal/processor-events")
                            .header(ProcessorEventController.TIMESTAMP_HEADER, ts)
                            .header(ProcessorEventController.SIGNATURE_HEADER, sig)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk());
        }

        POSTED_REFS.clear();
        STUB_DELAY_MS.set(350L); // 3 * 350ms = 1050ms > 600ms lease
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<LedgerOpWorker.WorkerStats> w1 = pool.submit(() -> ledgerOpWorker.processPendingOnce());
            Thread.sleep(720L); // Past original 600ms lease if renewal were missing
            Future<LedgerOpWorker.WorkerStats> w2 = pool.submit(() -> ledgerOpWorker.processPendingOnce());

            LedgerOpWorker.WorkerStats s1 = w1.get(10, TimeUnit.SECONDS);
            LedgerOpWorker.WorkerStats s2 = w2.get(10, TimeUnit.SECONDS);
            assertThat(s1.completed()).isEqualTo(3);
            assertThat(s2.claimed()).isZero();
            assertThat(POSTED_REFS).hasSize(3).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
