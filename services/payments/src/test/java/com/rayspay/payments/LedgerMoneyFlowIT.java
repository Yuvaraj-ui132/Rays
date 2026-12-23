package com.rayspay.payments;

import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.AdminTokenFilter;
import com.rayspay.payments.ledger.FeeCalculator;
import com.rayspay.payments.ledger.LedgerAccountManager;
import com.rayspay.payments.ledger.LedgerClient;
import com.rayspay.payments.ledger.LedgerJwtSigner;
import com.rayspay.payments.processor.ProcessorEventController;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class LedgerMoneyFlowIT {

    private static final String TEST_ADMIN_TOKEN = "it-payments-admin-token-at-least-32-chars!!";
    private static final String TEST_PROCESSOR_SECRET = "it-processor-hmac-secret-at-least-32-bytes!";
    private static final String TEST_LEDGER_JWT_SECRET = "it-ledger-hs256-jwt-secret-at-least-32-bytes";
    private static final String TEST_LEDGER_AUDIT_SECRET = "it-ledger-audit-hmac-secret-distinct-32-byte";
    private static final String SENTINEL_LEDGER_BODY = "SENSITIVE_LEDGER_500_BODY_DO_NOT_LOG";

    private static final Network LEDGER_NETWORK = Network.newNetwork();
    private static final AtomicBoolean FAIL_LEDGER_WITH_500 = new AtomicBoolean(false);
    private static final HttpClient PROXY_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static HttpServer proxyServer;
    private static String proxyBaseUrl;

    @Container
    static final PostgreSQLContainer<?> PAYMENTS_PG = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-payments-db-pw");

    @Container
    static final PostgreSQLContainer<?> LEDGER_PG = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withNetwork(LEDGER_NETWORK)
            .withNetworkAliases("ledger-pg")
            .withDatabaseName("rayspay_ledger_test")
            .withUsername("rayspay_ledger")
            .withPassword("test-ledger-db-pw");

    @Container
    static final GenericContainer<?> LEDGER = new GenericContainer<>(
            DockerImageName.parse("ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1"))
            .withNetwork(LEDGER_NETWORK)
            .dependsOn(LEDGER_PG)
            .withExposedPorts(8080)
            .withEnv("SPRING_PROFILES_ACTIVE", "cloud")
            .withEnv("PORT", "8080")
            .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://ledger-pg:5432/rayspay_ledger_test")
            .withEnv("SPRING_DATASOURCE_USERNAME", "rayspay_ledger")
            .withEnv("SPRING_DATASOURCE_PASSWORD", "test-ledger-db-pw")
            .withEnv("JWT_SECRET", TEST_LEDGER_JWT_SECRET)
            .withEnv("AUDIT_HMAC_SECRET", TEST_LEDGER_AUDIT_SECRET)
            .withEnv("LEDGERGUARD_SECURITY_JWT_ISSUER", "ledgerguard")
            .withEnv("LEDGERGUARD_DEV_AUTH_ENABLED", "false")
            .withEnv("KAFKA_ENABLED", "false")
            .withEnv("LEDGERGUARD_OUTBOX_KAFKA_ENABLED", "false")
            .withEnv("LEDGERGUARD_TRIAGE_AI_ENABLED", "false")
            .withEnv("SPRING_AI_CHAT_MODEL", "none")
            .withEnv("OPENAI_API_KEY", "disabled")
            .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

    @BeforeAll
    static void startProxy() throws IOException {
        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/", LedgerMoneyFlowIT::forwardOrFail);
        proxyServer.setExecutor(Executors.newCachedThreadPool());
        proxyServer.start();
        proxyBaseUrl = "http://127.0.0.1:" + proxyServer.getAddress().getPort();
    }

    @AfterAll
    static void stopProxyAndNetwork() {
        if (proxyServer != null) {
            proxyServer.stop(0);
        }
        LEDGER_NETWORK.close();
    }

    @AfterEach
    void resetProxyAndTriggers() {
        FAIL_LEDGER_WITH_500.set(false);
    }

    private static void forwardOrFail(HttpExchange exchange) throws IOException {
        if (FAIL_LEDGER_WITH_500.get()) {
            byte[] err = ("{\"type\":\"https://ledgerguard.io/errors/internal\",\"detail\":\""
                    + SENTINEL_LEDGER_BODY + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/problem+json");
            exchange.sendResponseHeaders(500, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
            return;
        }
        byte[] reqBody = exchange.getRequestBody().readAllBytes();
        String targetUrl = "http://" + LEDGER.getHost() + ":" + LEDGER.getMappedPort(8080)
                + exchange.getRequestURI().toString();
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(Duration.ofSeconds(15));
        for (String headerName : List.of("Authorization", "Idempotency-Key", "Content-Type", "Accept")) {
            String value = exchange.getRequestHeaders().getFirst(headerName);
            if (value != null) {
                builder.header(headerName, value);
            }
        }
        if (reqBody.length > 0) {
            builder.method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(reqBody));
        } else {
            builder.method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.noBody());
        }
        try {
            HttpResponse<byte[]> resp = PROXY_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            byte[] respBody = resp.body() == null ? new byte[0] : resp.body();
            String ct = resp.headers().firstValue("Content-Type").orElse("application/json");
            exchange.getResponseHeaders().add("Content-Type", ct);
            exchange.sendResponseHeaders(resp.statusCode(), respBody.length == 0 ? -1 : respBody.length);
            if (respBody.length > 0) {
                exchange.getResponseBody().write(respBody);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            exchange.sendResponseHeaders(502, -1);
        } finally {
            exchange.close();
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PAYMENTS_PG::getJdbcUrl);
        registry.add("spring.datasource.username", PAYMENTS_PG::getUsername);
        registry.add("spring.datasource.password", PAYMENTS_PG::getPassword);
        registry.add("payments.admin-token", () -> TEST_ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> TEST_PROCESSOR_SECRET);
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.simulator.shared-secret", () -> "it-simulator-hmac-secret-at-least-32-bytes!");
        registry.add("payments.hookmend.admin-token", () -> "it-hookmend-admin-token-at-least-32-chars!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-hookmend-ingest-secret-at-least-32-bytes");
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.ledger.base-url", () -> proxyBaseUrl);
        registry.add("payments.ledger.jwt-secret", () -> TEST_LEDGER_JWT_SECRET);
        registry.add("payments.ledger.jwt-issuer", () -> "ledgerguard");
        registry.add("payments.ledger.bootstrap-on-startup", () -> true);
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
    private LedgerAccountManager ledgerAccountManager;

    @Autowired
    private LedgerClient ledgerClient;

    @Autowired
    private LedgerJwtSigner ledgerJwtSigner;

    private record MerchantCreds(UUID id, String apiKey) {
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Money Flow Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(
                UUID.fromString(json.get("merchantId").asString()),
                json.get("apiKey").asString()
        );
    }

    private UUID createPayment(MerchantCreds m, long amountPaise) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "create-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":" + amountPaise + ",\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());
    }

    private String hmacSign(String timestamp, String eventId, byte[] rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_PROCESSOR_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + "." + eventId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(rawBody);
        return HexFormat.of().formatHex(mac.doFinal());
    }

    private MvcResult sendProcessorEvent(UUID eventId, UUID paymentId, String type, String reason) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", eventId.toString());
        body.put("paymentId", paymentId.toString());
        body.put("type", type);
        if (reason != null) {
            body.put("reason", reason);
        }
        byte[] raw = objectMapper.writeValueAsBytes(body);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = hmacSign(ts, eventId.toString(), raw);
        return mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, ts)
                        .header(ProcessorEventController.SIGNATURE_HEADER, sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andReturn();
    }

    private void authorize(UUID paymentId) throws Exception {
        MvcResult res = sendProcessorEvent(UUID.randomUUID(), paymentId, "authorization_succeeded", null);
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString()).get("status").asString())
                .isEqualTo("authorized");
    }

    private static String makeLuhnValid(String prefixDigits) {
        for (int check = 0; check <= 9; check++) {
            String candidate = prefixDigits + check;
            int sum = 0;
            boolean dbl = false;
            for (int i = candidate.length() - 1; i >= 0; i--) {
                int d = candidate.charAt(i) - '0';
                if (dbl) {
                    d *= 2;
                    if (d > 9) d -= 9;
                }
                sum += d;
                dbl = !dbl;
            }
            if (sum % 10 == 0) {
                return candidate;
            }
        }
        throw new IllegalStateException("No check digit");
    }

    private long getBalance(UUID accountId) {
        return ledgerClient.getAccount(accountId).balancePaise();
    }

    private int countReversalRequests(UUID captureJournalId) throws Exception {
        String token = ledgerJwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, List.of("OPS_MAKER"));
        int total = 0;
        for (int page = 0; page < 20; page++) {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + LEDGER.getHost() + ":" + LEDGER.getMappedPort(8080)
                            + "/api/v1/reversal-requests?page=" + page + "&size=100"))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> resp = PROXY_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            JsonNode root = objectMapper.readTree(resp.body());
            for (JsonNode item : root.get("content")) {
                if (captureJournalId.toString().equals(item.get("journalEntryId").asString())) {
                    total++;
                }
            }
            if (root.has("last") && root.get("last").asBoolean()) {
                break;
            }
        }
        return total;
    }

    private int countJournalsByReference(String referenceId) throws Exception {
        String token = ledgerJwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, List.of("OPS_MAKER"));
        int total = 0;
        for (int page = 0; page < 20; page++) {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + LEDGER.getHost() + ":" + LEDGER.getMappedPort(8080)
                            + "/api/v1/journals?page=" + page + "&size=100"))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> resp = PROXY_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            JsonNode root = objectMapper.readTree(resp.body());
            for (JsonNode item : root.get("content")) {
                if (referenceId.equals(item.get("referenceId").asString())) {
                    total++;
                }
            }
            if (root.has("last") && root.get("last").asBoolean()) {
                break;
            }
        }
        return total;
    }

    @Test
    void idempotentAccountCreationRecoversAfterLocalWipe() throws Exception {
        LedgerAccountManager.GlobalAccounts firstGlobals = ledgerAccountManager.getOrEnsureGlobalAccounts();
        jdbcTemplate.update("DELETE FROM ledger_accounts");
        LedgerAccountManager.GlobalAccounts secondGlobals = ledgerAccountManager.getOrEnsureGlobalAccounts();

        assertThat(secondGlobals.clearingAccountId()).isEqualTo(firstGlobals.clearingAccountId());
        assertThat(secondGlobals.feesAccountId()).isEqualTo(firstGlobals.feesAccountId());

        MerchantCreds m = bootstrapMerchant();
        UUID firstMerchantAcct = ledgerAccountManager.ensureMerchantAccount(m.id());
        jdbcTemplate.update("UPDATE merchants SET ledger_account_id = NULL WHERE id = ?", m.id());
        UUID secondMerchantAcct = ledgerAccountManager.ensureMerchantAccount(m.id());
        assertThat(secondMerchantAcct).isEqualTo(firstMerchantAcct);
    }

    @Test
    void fullHappyPathAndReplayBalancesAccountsThenReturnsToZero(CapturedOutput output) throws Exception {
        MerchantCreds m = bootstrapMerchant();
        LedgerAccountManager.GlobalAccounts globals = ledgerAccountManager.getOrEnsureGlobalAccounts();
        UUID merchantAcct = ledgerAccountManager.ensureMerchantAccount(m.id());

        long clearingBefore = getBalance(globals.clearingAccountId());
        long feesBefore = getBalance(globals.feesAccountId());
        assertThat(getBalance(merchantAcct)).isZero();

        long amount = 10000L;
        long expectedFee = FeeCalculator.calculateFeePaise(amount);
        long expectedNet = amount - expectedFee;

        UUID paymentId = createPayment(m, amount);
        authorize(paymentId);

        String capKey = "cap-" + UUID.randomUUID();
        MvcResult capRes = mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, capKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("captured"))
                .andExpect(jsonPath("$.amountPaise").value(amount))
                .andExpect(jsonPath("$.feePaise").value(expectedFee))
                .andExpect(jsonPath("$.netPaise").value(expectedNet))
                .andReturn();
        UUID captureJournalId = UUID.fromString(
                objectMapper.readTree(capRes.getResponse().getContentAsString()).get("ledgerCaptureJournalId").asString());

        // Replay capture returns stored response with Idempotent-Replayed: true
        MvcResult capReplay = mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, capKey))
                .andExpect(status().isOk())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();
        assertThat(objectMapper.readTree(capReplay.getResponse().getContentAsString()))
                .isEqualTo(objectMapper.readTree(capRes.getResponse().getContentAsString()));

        // Verify all three LedgerGuard accounts
        assertThat(getBalance(globals.clearingAccountId()) - clearingBefore).isEqualTo(amount);
        assertThat(getBalance(merchantAcct)).isEqualTo(expectedNet);
        assertThat(getBalance(globals.feesAccountId()) - feesBefore).isEqualTo(expectedFee);

        // Refund full amount and verify balances return to zero
        String refKey = "ref-" + UUID.randomUUID();
        MvcResult refRes = mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, refKey))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("refunded"))
                .andExpect(jsonPath("$.ledgerCaptureJournalId").value(captureJournalId.toString()))
                .andExpect(jsonPath("$.ledgerRefundJournalId").isNotEmpty())
                .andReturn();

        // Replay refund returns stored response
        MvcResult refReplay = mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, refKey))
                .andExpect(status().isCreated())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();
        assertThat(objectMapper.readTree(refReplay.getResponse().getContentAsString()))
                .isEqualTo(objectMapper.readTree(refRes.getResponse().getContentAsString()));

        assertThat(getBalance(globals.clearingAccountId())).isEqualTo(clearingBefore);
        assertThat(getBalance(merchantAcct)).isZero();
        assertThat(getBalance(globals.feesAccountId())).isEqualTo(feesBefore);

        // Verify DB persisted journal IDs
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, ledger_capture_journal_id, ledger_refund_journal_id FROM payments WHERE id = ?",
                paymentId);
        assertThat(row.get("status")).isEqualTo("refunded");
        assertThat(row.get("ledger_capture_journal_id")).isEqualTo(captureJournalId);
        assertThat(row.get("ledger_refund_journal_id")).isNotNull();

        // Verify zero secret leakage in logs
        String logs = output.getAll();
        assertThat(logs)
                .doesNotContain(TEST_ADMIN_TOKEN)
                .doesNotContain(TEST_PROCESSOR_SECRET)
                .doesNotContain(TEST_LEDGER_JWT_SECRET)
                .doesNotContain(m.apiKey());
    }

    @Test
    void handlesFeeEdgeCasesIncludingZeroFeeAndSeniorCheckerThreshold() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        LedgerAccountManager.GlobalAccounts globals = ledgerAccountManager.getOrEnsureGlobalAccounts();
        UUID merchantAcct = ledgerAccountManager.ensureMerchantAccount(m.id());

        long clearingBefore = getBalance(globals.clearingAccountId());
        long feesBefore = getBalance(globals.feesAccountId());

        long[] amounts = {1L, 49L, 50L, 51L, 100L, 101L, 10_000_000L};
        for (long amount : amounts) {
            long expectedFee = FeeCalculator.calculateFeePaise(amount);
            long expectedNet = amount - expectedFee;

            UUID paymentId = createPayment(m, amount);
            authorize(paymentId);

            mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "cap-edge-" + paymentId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.feePaise").value(expectedFee))
                    .andExpect(jsonPath("$.netPaise").value(expectedNet));

            assertThat(getBalance(globals.clearingAccountId()) - clearingBefore).isEqualTo(amount);
            assertThat(getBalance(merchantAcct)).isEqualTo(expectedNet);
            assertThat(getBalance(globals.feesAccountId()) - feesBefore).isEqualTo(expectedFee);

            mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ref-edge-" + paymentId))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.status").value("refunded"));

            assertThat(getBalance(globals.clearingAccountId())).isEqualTo(clearingBefore);
            assertThat(getBalance(merchantAcct)).isZero();
            assertThat(getBalance(globals.feesAccountId())).isEqualTo(feesBefore);
        }
    }

    @Test
    void enforcesStateRulesAndTenantIsolationOnCaptureAndRefund() throws Exception {
        MerchantCreds mA = bootstrapMerchant();
        MerchantCreds mB = bootstrapMerchant();

        UUID paymentId = createPayment(mA, 5000L);

        // Other merchant gets 404
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mB.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "other-cap-" + UUID.randomUUID()))
                .andExpect(status().isNotFound());

        // Capture before auth -> 409
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "early-cap-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));

        // Refund before capture -> 409
        authorize(paymentId);
        mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "early-ref-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));

        // Capture once succeeds; second capture with new key -> 409
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ok-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "dup-cap-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));

        // Refund once succeeds; second refund with new key -> 409
        mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ok-ref-" + UUID.randomUUID()))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "dup-ref-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));

        assertThat(countJournalsByReference("capture:" + paymentId)).isEqualTo(1);
    }

    @Test
    void parallelCapturesAndRefundsProduceSingleJournalEach() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID paymentId = createPayment(m, 20000L);
        authorize(paymentId);

        int threads = 10;
        List<Integer> capStatuses = runConcurrentRequests(threads, i -> mockMvc.perform(
                        post("/v1/payments/" + paymentId + "/capture")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "race-cap-" + i + "-" + UUID.randomUUID()))
                .andReturn().getResponse().getStatus());
        assertThat(capStatuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
        assertThat(capStatuses.stream().filter(s -> s == 409).count()).isEqualTo(threads - 1);
        assertThat(countJournalsByReference("capture:" + paymentId)).isEqualTo(1);

        UUID captureJournalId = jdbcTemplate.queryForObject(
                "SELECT ledger_capture_journal_id FROM payments WHERE id = ?", UUID.class, paymentId);

        List<Integer> refStatuses = runConcurrentRequests(threads, i -> mockMvc.perform(
                        post("/v1/payments/" + paymentId + "/refunds")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "race-ref-" + i + "-" + UUID.randomUUID()))
                .andReturn().getResponse().getStatus());
        assertThat(refStatuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
        assertThat(refStatuses.stream().filter(s -> s == 409).count()).isEqualTo(threads - 1);
        assertThat(countReversalRequests(captureJournalId)).isEqualTo(1);
    }

    @Test
    void failureInjection500AndLocalCrashAfterLedgerCommitAreSafeToRetry(CapturedOutput output) throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID paymentId = createPayment(m, 15000L);
        authorize(paymentId);

        // 1) Ledger returns 500 -> payments returns 503, leaves payment authorized, writes nothing locally, no body leak
        FAIL_LEDGER_WITH_500.set(true);
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fail500-" + UUID.randomUUID()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_UNAVAILABLE"));
        FAIL_LEDGER_WITH_500.set(false);

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId))
                .isEqualTo("authorized");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.captured'",
                Integer.class, paymentId)).isZero();
        assertThat(output.getAll()).doesNotContain(SENTINEL_LEDGER_BODY);

        // 2) Crash after LedgerGuard journal commit but before local commit -> retry yields exactly 1 journal
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION fail_test_capture_outbox() RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.event_type = 'payment.captured' AND NEW.aggregate_id = '%s'::uuid THEN
                        RAISE EXCEPTION 'simulated local commit crash';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                """.formatted(paymentId));
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_fail_test_capture_outbox
                BEFORE INSERT ON outbox_events
                FOR EACH ROW EXECUTE FUNCTION fail_test_capture_outbox();
                """);
        try {
            mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "crash-cap-1-" + UUID.randomUUID()))
                    .andExpect(status().isInternalServerError());
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS trg_fail_test_capture_outbox ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS fail_test_capture_outbox()");
        }

        // Ledger journal already exists, local payment is still authorized
        assertThat(countJournalsByReference("capture:" + paymentId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId))
                .isEqualTo("authorized");

        // Retry completes locally and attaches the SAME single ledger journal
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "crash-cap-2-" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("captured"));
        assertThat(countJournalsByReference("capture:" + paymentId)).isEqualTo(1);

        // 3) Reversal crash after LedgerGuard approval before local commit -> retry yields 1 reversal request
        UUID captureJournalId = jdbcTemplate.queryForObject(
                "SELECT ledger_capture_journal_id FROM payments WHERE id = ?", UUID.class, paymentId);
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION fail_test_refund_outbox() RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.event_type = 'payment.refunded' AND NEW.aggregate_id = '%s'::uuid THEN
                        RAISE EXCEPTION 'simulated local refund crash';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                """.formatted(paymentId));
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_fail_test_refund_outbox
                BEFORE INSERT ON outbox_events
                FOR EACH ROW EXECUTE FUNCTION fail_test_refund_outbox();
                """);
        try {
            mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "crash-ref-1-" + UUID.randomUUID()))
                    .andExpect(status().isInternalServerError());
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS trg_fail_test_refund_outbox ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS fail_test_refund_outbox()");
        }
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId))
                .isEqualTo("captured");
        assertThat(countReversalRequests(captureJournalId)).isEqualTo(1);

        mockMvc.perform(post("/v1/payments/" + paymentId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "crash-ref-2-" + UUID.randomUUID()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("refunded"));
        assertThat(countReversalRequests(captureJournalId)).isEqualTo(1);

        // 4) Reversal retry when a PENDING reversal request already exists in LedgerGuard
        UUID payment2 = createPayment(m, 8000L);
        authorize(payment2);
        MvcResult cap2 = mockMvc.perform(post("/v1/payments/" + payment2 + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "cap2-" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andReturn();
        UUID cap2Journal = UUID.fromString(
                objectMapper.readTree(cap2.getResponse().getContentAsString()).get("ledgerCaptureJournalId").asString());
        String makerToken = ledgerJwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, List.of("OPS_MAKER"));
        HttpRequest pendingReq = HttpRequest.newBuilder()
                .uri(URI.create("http://" + LEDGER.getHost() + ":" + LEDGER.getMappedPort(8080)
                        + "/api/v1/journals/" + cap2Journal + "/reversal-requests"))
                .header("Authorization", "Bearer " + makerToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"refund:" + payment2 + "\"}"))
                .build();
        assertThat(PROXY_CLIENT.send(pendingReq, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(201);

        mockMvc.perform(post("/v1/payments/" + payment2 + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "ref2-" + UUID.randomUUID()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("refunded"));
        assertThat(countReversalRequests(cap2Journal)).isEqualTo(1);
    }

    @Test
    void processorEventSecurityValidationReplayAndIgnoredCases(CapturedOutput output) throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID paymentId = createPayment(m, 12000L);

        // Missing headers -> 401
        mockMvc.perform(post("/internal/processor-events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        // Merchant API key cannot access processor endpoint -> 401
        mockMvc.perform(post("/internal/processor-events")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        // Admin token cannot access processor endpoint -> 401
        mockMvc.perform(post("/internal/processor-events")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        // Processor signature cannot access /v1/** -> 401
        byte[] dummyBody = "{}".getBytes(StandardCharsets.UTF_8);
        String nowTs = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(get("/v1/payments")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, nowTs)
                        .header(ProcessorEventController.SIGNATURE_HEADER, hmacSign(nowTs, UUID.randomUUID().toString(), dummyBody)))
                .andExpect(status().isUnauthorized());

        // Bad signature -> 401
        UUID evId = UUID.randomUUID();
        byte[] validPayload = objectMapper.writeValueAsBytes(Map.of(
                "eventId", evId.toString(),
                "paymentId", paymentId.toString(),
                "type", "authorization_succeeded"));
        mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, nowTs)
                        .header(ProcessorEventController.SIGNATURE_HEADER, "deadbeef".repeat(8))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isUnauthorized());

        // Expired timestamp -> 401
        String oldTs = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());
        mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, oldTs)
                        .header(ProcessorEventController.SIGNATURE_HEADER, hmacSign(oldTs, evId.toString(), validPayload))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isUnauthorized());

        // Unknown payment -> 404 (no orphan row in processor_events)
        UUID unknownEventId = UUID.randomUUID();
        MvcResult unknownRes = sendProcessorEvent(unknownEventId, UUID.randomUUID(), "authorization_succeeded", null);
        assertThat(unknownRes.getResponse().getStatus()).isEqualTo(404);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM processor_events WHERE event_id = ?", Integer.class, unknownEventId)).isZero();

        // Unknown field -> 400
        UUID badFieldEvent = UUID.randomUUID();
        byte[] extraFieldBody = objectMapper.writeValueAsBytes(Map.of(
                "eventId", badFieldEvent.toString(),
                "paymentId", paymentId.toString(),
                "type", "authorization_succeeded",
                "extra", "nope"));
        mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, nowTs)
                        .header(ProcessorEventController.SIGNATURE_HEADER, hmacSign(nowTs, badFieldEvent.toString(), extraFieldBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(extraFieldBody))
                .andExpect(status().isBadRequest());

        // Card-like string in reason -> 422 and never echoed or logged
        String luhnCard = makeLuhnValid("453201511283036");
        UUID cardEvent = UUID.randomUUID();
        MvcResult cardRes = sendProcessorEvent(cardEvent, paymentId, "authorization_failed", "bad " + luhnCard);
        assertThat(cardRes.getResponse().getStatus()).isEqualTo(422);
        assertThat(cardRes.getResponse().getContentAsString()).doesNotContain(luhnCard);
        assertThat(output.getAll()).doesNotContain(luhnCard);

        // Valid authorization_succeeded + replay returns identical result and writes 1 outbox row
        UUID authEventId = UUID.randomUUID();
        MvcResult first = sendProcessorEvent(authEventId, paymentId, "authorization_succeeded", null);
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        MvcResult replay = sendProcessorEvent(authEventId, paymentId, "authorization_succeeded", null);
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()))
                .isEqualTo(objectMapper.readTree(first.getResponse().getContentAsString()));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.authorized'",
                Integer.class, paymentId)).isEqualTo(1);

        // Capture then send late processor event -> 200 {"result":"ignored"}
        mockMvc.perform(post("/v1/payments/" + paymentId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "late-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk());
        MvcResult ignored = sendProcessorEvent(UUID.randomUUID(), paymentId, "authorization_failed", "late bank timeout");
        assertThat(ignored.getResponse().getStatus()).isEqualTo(200);
        assertThat(objectMapper.readTree(ignored.getResponse().getContentAsString()).get("result").asString())
                .isEqualTo("ignored");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId))
                .isEqualTo("captured");
    }

    @Test
    void moneyIntegrityHoldsAcrossRandomizedFixedSeedSequence() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        LedgerAccountManager.GlobalAccounts globals = ledgerAccountManager.getOrEnsureGlobalAccounts();
        UUID merchantAcct = ledgerAccountManager.ensureMerchantAccount(m.id());

        long clearingBefore = getBalance(globals.clearingAccountId());
        long feesBefore = getBalance(globals.feesAccountId());

        Random rng = new Random(42L);
        long expectedGross = 0L;
        long expectedNet = 0L;
        long expectedFee = 0L;
        List<PaymentTrack> tracked = new ArrayList<>();

        for (int i = 0; i < 20; i++) {
            int action = tracked.isEmpty() ? 0 : rng.nextInt(4);
            if (action == 0 || tracked.size() < 3) {
                long amount = 1L + rng.nextInt(200_000);
                UUID id = createPayment(m, amount);
                tracked.add(new PaymentTrack(id, amount, "created"));
            } else {
                PaymentTrack p = tracked.get(rng.nextInt(tracked.size()));
                if ("created".equals(p.status)) {
                    if (rng.nextInt(5) == 0) {
                        sendProcessorEvent(UUID.randomUUID(), p.id, "authorization_failed", "insufficient funds");
                        p.status = "failed";
                    } else {
                        authorize(p.id);
                        p.status = "authorized";
                    }
                } else if ("authorized".equals(p.status)) {
                    mockMvc.perform(post("/v1/payments/" + p.id + "/capture")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                                    .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "rnd-cap-" + UUID.randomUUID()))
                            .andExpect(status().isOk());
                    long fee = FeeCalculator.calculateFeePaise(p.amount);
                    expectedGross += p.amount;
                    expectedFee += fee;
                    expectedNet += (p.amount - fee);
                    p.status = "captured";
                } else if ("captured".equals(p.status)) {
                    mockMvc.perform(post("/v1/payments/" + p.id + "/refunds")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                                    .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "rnd-ref-" + UUID.randomUUID()))
                            .andExpect(status().isCreated());
                    long fee = FeeCalculator.calculateFeePaise(p.amount);
                    expectedGross -= p.amount;
                    expectedFee -= fee;
                    expectedNet -= (p.amount - fee);
                    p.status = "refunded";
                }
            }
        }

        long clearingDelta = getBalance(globals.clearingAccountId()) - clearingBefore;
        long merchantBal = getBalance(merchantAcct);
        long feesDelta = getBalance(globals.feesAccountId()) - feesBefore;

        assertThat(clearingDelta).isEqualTo(expectedGross);
        assertThat(merchantBal).isEqualTo(expectedNet);
        assertThat(feesDelta).isEqualTo(expectedFee);
        assertThat(merchantBal + feesDelta).isEqualTo(clearingDelta);
    }

    private static final class PaymentTrack {
        final UUID id;
        final long amount;
        String status;

        PaymentTrack(UUID id, long amount, String status) {
            this.id = id;
            this.amount = amount;
            this.status = status;
        }
    }

    private static List<Integer> runConcurrentRequests(int count, IntCallable task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final int idx = i;
            futures.add(pool.submit((Callable<Integer>) () -> {
                ready.countDown();
                go.await();
                return task.call(idx);
            }));
        }
        ready.await();
        go.countDown();
        List<Integer> statuses = new ArrayList<>(count);
        for (Future<Integer> f : futures) {
            statuses.add(f.get());
        }
        pool.shutdown();
        return statuses;
    }

    @FunctionalInterface
    private interface IntCallable {
        int call(int index) throws Exception;
    }
}
