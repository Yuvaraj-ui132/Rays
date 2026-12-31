package com.rays.payments.checkout;

import com.rays.payments.auth.AdminTokenFilter;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CheckoutInternalIT {

    private static final String ADMIN_TOKEN = "it-ci-admin-token-at-least-32-characters!!";
    private static final String CHECKOUT_SECRET = "it-ci-checkout-secret-at-least-32-bytes!!!";
    private static final AtomicInteger SIM_CALLS = new AtomicInteger(0);
    private static HttpServer simServer;
    private static String simBaseUrl;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-pw");

    @BeforeAll
    static void startMockSimulator() throws IOException {
        simServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        simServer.createContext("/v1/authorize", exchange -> {
            SIM_CALLS.incrementAndGet();
            byte[] resp = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        simServer.start();
        simBaseUrl = "http://127.0.0.1:" + simServer.getAddress().getPort();
    }

    @AfterAll
    static void stopMockSimulator() {
        if (simServer != null) {
            simServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "it-ci-processor-secret-at-least-32-bytes!!");
        registry.add("payments.checkout.internal-secret", () -> CHECKOUT_SECRET);
        registry.add("payments.simulator.base-url", () -> simBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> "it-ci-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-ci-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-ci-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.jwt-secret", () -> "it-ci-ledger-jwt-secret-at-least-32-bytes!");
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
    private CheckoutInternalSecretValidator validator;

    private record SessionInfo(UUID id, String token) {
    }

    private SessionInfo createSession(long amount, String feePayer) throws Exception {
        MvcResult mRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"CI Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String apiKey = objectMapper.readTree(mRes.getResponse().getContentAsString()).get("apiKey").asString();

        MvcResult sRes = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":" + amount + ",\"currency\":\"INR\",\"fee_payer\":\"" + feePayer + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(sRes.getResponse().getContentAsString());
        String url = json.get("url").asString();
        return new SessionInfo(
                UUID.fromString(json.get("id").asString()),
                url.substring(url.lastIndexOf('/') + 1)
        );
    }

    private MvcResult signedPost(String path, String jsonBody) throws Exception {
        byte[] raw = jsonBody.getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String reqId = UUID.randomUUID().toString();
        String sig = validator.sign(ts, reqId, raw);
        return mockMvc.perform(post(path)
                        .header(CheckoutInternalController.TIMESTAMP_HEADER, ts)
                        .header(CheckoutInternalController.REQUEST_ID_HEADER, reqId)
                        .header(CheckoutInternalController.SIGNATURE_HEADER, sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andReturn();
    }

    @Test
    void rejectsBadHmacAndAdminTokenOnInternalCheckout() throws Exception {
        mockMvc.perform(post("/internal/checkout/lookup")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + "a".repeat(43) + "\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/internal/checkout/lookup")
                        .header(CheckoutInternalController.TIMESTAMP_HEADER, String.valueOf(Instant.now().getEpochSecond()))
                        .header(CheckoutInternalController.REQUEST_ID_HEADER, UUID.randomUUID().toString())
                        .header(CheckoutInternalController.SIGNATURE_HEADER, "deadbeef".repeat(8))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + "a".repeat(43) + "\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void lookupPayReplayExpiryAndMethodValidationWork() throws Exception {
        SessionInfo s = createSession(10000L, "customer");

        MvcResult lookup = signedPost("/internal/checkout/lookup", "{\"token\":\"" + s.token() + "\"}");
        assertThat(lookup.getResponse().getStatus()).isEqualTo(200);
        JsonNode lJson = objectMapper.readTree(lookup.getResponse().getContentAsString());
        assertThat(lJson.get("amount").asLong()).isEqualTo(10000L);
        assertThat(lJson.get("fee").asLong()).isEqualTo(200L);
        assertThat(lJson.get("total").asLong()).isEqualTo(10200L);
        assertThat(lJson.get("status").asString()).isEqualTo("open");

        // Invalid method -> 400
        MvcResult badMethod = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + s.token() + "\",\"method\":\"crypto\",\"outcome\":\"approve\"}");
        assertThat(badMethod.getResponse().getStatus()).isEqualTo(400);

        // First pay -> 202
        MvcResult pay1 = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + s.token() + "\",\"method\":\"upi\",\"outcome\":\"approve\"}");
        assertThat(pay1.getResponse().getStatus()).isEqualTo(202);
        assertThat(objectMapper.readTree(pay1.getResponse().getContentAsString()).get("replayed").asBoolean()).isFalse();

        // Replay -> 200 replayed:true (still 1 payment row)
        MvcResult pay2 = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + s.token() + "\",\"method\":\"upi\",\"outcome\":\"approve\"}");
        assertThat(pay2.getResponse().getStatus()).isEqualTo(200);
        assertThat(objectMapper.readTree(pay2.getResponse().getContentAsString()).get("replayed").asBoolean()).isTrue();

        // Expired session -> 409
        SessionInfo exp = createSession(5000L, "merchant");
        jdbcTemplate.update("UPDATE checkout_sessions SET expires_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)), exp.id());
        MvcResult expPay = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + exp.token() + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(expPay.getResponse().getStatus()).isEqualTo(409);
    }

    @Test
    void concurrentDoublePayCreatesExactlyOnePayment() throws Exception {
        SessionInfo s = createSession(7500L, "merchant");
        int beforeCalls = SIM_CALLS.get();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Integer> task = () -> {
                    ready.countDown();
                    go.await();
                    return signedPost("/internal/checkout/pay",
                            "{\"token\":\"" + s.token() + "\",\"method\":\"card\",\"outcome\":\"approve\"}")
                            .getResponse().getStatus();
                };
                futures.add(pool.submit(task));
            }
            ready.await();
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : futures) {
                statuses.add(f.get());
            }
            assertThat(statuses.stream().filter(st -> st == 202).count()).isEqualTo(1);
            assertThat(statuses.stream().filter(st -> st == 200).count()).isEqualTo(threads - 1);
            assertThat(SIM_CALLS.get() - beforeCalls).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void merchantSessionReadDerivesProcessingAndDuplicateClientRefReturns409() throws Exception {
        MvcResult mRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Ref Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String apiKey = objectMapper.readTree(mRes.getResponse().getContentAsString()).get("apiKey").asString();
        String clientRef = "dup-ref-" + UUID.randomUUID();

        MvcResult s1Res = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"currency\":\"INR\",\"client_reference\":\"" + clientRef + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode s1Json = objectMapper.readTree(s1Res.getResponse().getContentAsString());
        UUID s1Id = UUID.fromString(s1Json.get("id").asString());
        String s1Token = s1Json.get("url").asString().substring(s1Json.get("url").asString().lastIndexOf('/') + 1);

        MvcResult pay1 = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + s1Token + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(pay1.getResponse().getStatus()).isEqualTo(202);

        // Merchant GET now derives "processing" while payment is in flight
        mockMvc.perform(get("/v1/checkout/sessions/" + s1Id)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processing"));

        // Second session reusing client_reference fails with 409 DUPLICATE_MERCHANT_REFERENCE (not 500)
        MvcResult s2Res = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"currency\":\"INR\",\"client_reference\":\"" + clientRef + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode s2Json = objectMapper.readTree(s2Res.getResponse().getContentAsString());
        String s2Token = s2Json.get("url").asString().substring(s2Json.get("url").asString().lastIndexOf('/') + 1);

        MvcResult pay2 = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + s2Token + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(pay2.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(pay2.getResponse().getContentAsString()).get("code").asString())
                .isEqualTo("DUPLICATE_MERCHANT_REFERENCE");
    }

    @Test
    void disabledMerchantBlocksOpenCheckoutLookupStatusAndPayButAllowsExistingPaymentReplay() throws Exception {
        // 1) Open unpaid session: once merchant is disabled, lookup/status/pay all return 404
        MvcResult mRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Disable Me " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode mJson = objectMapper.readTree(mRes.getResponse().getContentAsString());
        UUID merchantId = UUID.fromString(mJson.get("merchantId").asString());
        String apiKey = mJson.get("apiKey").asString();

        MvcResult openRes = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":6000,\"currency\":\"INR\",\"fee_payer\":\"merchant\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode openJson = objectMapper.readTree(openRes.getResponse().getContentAsString());
        UUID openSessionId = UUID.fromString(openJson.get("id").asString());
        String openToken = openJson.get("url").asString().substring(openJson.get("url").asString().lastIndexOf('/') + 1);

        // Also create a second session and start paying it BEFORE disabling the merchant
        MvcResult paidRes = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":4000,\"currency\":\"INR\",\"fee_payer\":\"merchant\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode paidJson = objectMapper.readTree(paidRes.getResponse().getContentAsString());
        String paidToken = paidJson.get("url").asString().substring(paidJson.get("url").asString().lastIndexOf('/') + 1);
        MvcResult firstPay = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + paidToken + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(firstPay.getResponse().getStatus()).isEqualTo(202);

        // Sanity: unpaid session is visible while merchant is active
        assertThat(signedPost("/internal/checkout/lookup", "{\"token\":\"" + openToken + "\"}")
                .getResponse().getStatus()).isEqualTo(200);

        // Disable the merchant
        mockMvc.perform(post("/v1/admin/merchants/" + merchantId + "/disable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());

        int simCallsBefore = SIM_CALLS.get();

        // Open unpaid session is now blocked (404) on lookup, status, and pay
        assertThat(signedPost("/internal/checkout/lookup", "{\"token\":\"" + openToken + "\"}")
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(signedPost("/internal/checkout/status", "{\"token\":\"" + openToken + "\"}")
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(signedPost("/internal/checkout/pay",
                "{\"token\":\"" + openToken + "\",\"method\":\"card\",\"outcome\":\"approve\"}")
                .getResponse().getStatus()).isEqualTo(404);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT payment_id FROM checkout_sessions WHERE id = ?", UUID.class, openSessionId)).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE merchant_id = ?", Integer.class, merchantId)).isEqualTo(1);
        assertThat(SIM_CALLS.get()).isEqualTo(simCallsBefore);

        // Already-submitted session remains viewable and replays truthfully without creating a second payment
        assertThat(signedPost("/internal/checkout/lookup", "{\"token\":\"" + paidToken + "\"}")
                .getResponse().getStatus()).isEqualTo(200);
        assertThat(signedPost("/internal/checkout/status", "{\"token\":\"" + paidToken + "\"}")
                .getResponse().getStatus()).isEqualTo(200);
        MvcResult replayPay = signedPost("/internal/checkout/pay",
                "{\"token\":\"" + paidToken + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(replayPay.getResponse().getStatus()).isEqualTo(200);
        assertThat(objectMapper.readTree(replayPay.getResponse().getContentAsString()).get("replayed").asBoolean()).isTrue();
        assertThat(SIM_CALLS.get()).isEqualTo(simCallsBefore);
    }
}
