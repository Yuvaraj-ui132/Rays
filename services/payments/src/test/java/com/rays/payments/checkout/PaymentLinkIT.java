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
import java.time.Duration;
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
class PaymentLinkIT {

    private static final String ADMIN_TOKEN = "it-pl-admin-token-at-least-32-characters!!!";
    private static final String CHECKOUT_SECRET = "it-pl-checkout-secret-at-least-32-bytes!!!!";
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
        registry.add("payments.processor-secret", () -> "it-pl-processor-secret-at-least-32-bytes!!!");
        registry.add("payments.checkout.internal-secret", () -> CHECKOUT_SECRET);
        registry.add("payments.simulator.base-url", () -> simBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> "it-pl-simulator-secret-at-least-32-bytes!!!");
        registry.add("payments.hookmend.admin-token", () -> "it-pl-hookmend-admin-at-least-32-chars!!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-pl-hookmend-ingest-at-least-32-bytes!!!!");
        registry.add("payments.ledger.jwt-secret", () -> "it-pl-ledger-jwt-secret-at-least-32-bytes!!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.ledger-ops.enabled", () -> false);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
        registry.add("payments.auth.signup-enabled", () -> true);
        registry.add("payments.auth.bcrypt-strength", () -> 10);
        registry.add("payments.auth.signup-ip-per-minute", () -> 100);
        registry.add("payments.auth.login-ip-per-minute", () -> 100);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CheckoutInternalSecretValidator validator;

    private record MerchantCreds(UUID merchantId, String apiKey) {
    }

    private record LinkInfo(UUID id, String publicId, String url) {
    }

    private MerchantCreds createMerchant(String name) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(UUID.fromString(json.get("merchantId").asString()), json.get("apiKey").asString());
    }

    private String signupSessionToken(String email) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessName\":\"Session Merchant\",\"email\":\"" + email + "\",\"password\":\"strong-test-password-123\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionToken").asString();
    }

    private LinkInfo createLink(String bearerToken, long amountPaise, String description, String feePayer, String expiresAt)
            throws Exception {
        StringBuilder body = new StringBuilder();
        body.append("{\"amount\":").append(amountPaise)
                .append(",\"description\":\"").append(description).append("\"");
        if (feePayer != null) {
            body.append(",\"fee_payer\":\"").append(feePayer).append("\"");
        }
        if (expiresAt != null) {
            body.append(",\"expires_at\":\"").append(expiresAt).append("\"");
        }
        body.append("}");
        MvcResult res = mockMvc.perform(post("/v1/payment-links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.toString()))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new LinkInfo(
                UUID.fromString(json.get("id").asString()),
                json.get("public_id").asString(),
                json.get("url").asString()
        );
    }

    private MvcResult signedInternalPost(String path, String jsonBody) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String reqId = UUID.randomUUID().toString();
        String sig = validator.sign(ts, reqId, jsonBody.getBytes(StandardCharsets.UTF_8));
        return mockMvc.perform(post(path)
                        .header(CheckoutInternalController.TIMESTAMP_HEADER, ts)
                        .header(CheckoutInternalController.REQUEST_ID_HEADER, reqId)
                        .header(CheckoutInternalController.SIGNATURE_HEADER, sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andReturn();
    }

    @Test
    void crudWorksWithApiKeyAndSessionTokenAndEnforcesMerchantIsolation() throws Exception {
        MerchantCreds m1 = createMerchant("PL Merchant A");
        MerchantCreds m2 = createMerchant("PL Merchant B");
        String sessionToken = signupSessionToken("pl-session-" + UUID.randomUUID() + "@example.com");

        // API key creates link with default 7-day expiry
        Instant before = Instant.now();
        LinkInfo linkA = createLink(m1.apiKey(), 15_000, "Coffee Order", "customer", null);
        assertThat(linkA.publicId()).matches("^pl_[A-Za-z0-9_-]{43}$");
        assertThat(linkA.url()).endsWith("/p/" + linkA.publicId());

        // URL / public_id can be copied again later on GET and list
        MvcResult getA = mockMvc.perform(get("/v1/payment-links/" + linkA.id())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m1.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.public_id").value(linkA.publicId()))
                .andExpect(jsonPath("$.fee_payer").value("customer"))
                .andExpect(jsonPath("$.status").value("active"))
                .andReturn();
        Instant expiresAt = Instant.parse(objectMapper.readTree(getA.getResponse().getContentAsString()).get("expires_at").asString());
        assertThat(expiresAt).isBetween(before.plus(Duration.ofDays(6)), before.plus(Duration.ofDays(8)));

        // Session token can create, list, view, deactivate its own link
        LinkInfo linkS = createLink(sessionToken, 5_000, "Session Link", "merchant", null);
        mockMvc.perform(get("/v1/payment-links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(linkS.id().toString()));
        mockMvc.perform(post("/v1/payment-links/" + linkS.id() + "/deactivate")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("deactivated"));

        // Merchant B cannot see or deactivate Merchant A's link
        mockMvc.perform(get("/v1/payment-links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m2.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/v1/payment-links/" + linkA.id())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m2.apiKey()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/payment-links/" + linkA.id() + "/deactivate")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m2.apiKey()))
                .andExpect(status().isNotFound());

        // Public lookup never exposes internal merchantId, paymentId, or session token
        MvcResult lookup = signedInternalPost("/internal/checkout/links/lookup",
                "{\"publicId\":\"" + linkA.publicId() + "\"}");
        assertThat(lookup.getResponse().getStatus()).isEqualTo(200);
        String lookupJson = lookup.getResponse().getContentAsString();
        assertThat(lookupJson).doesNotContain(m1.merchantId().toString());
        assertThat(lookupJson).doesNotContain("paymentId");
        assertThat(lookupJson).doesNotContain("token");
        assertThat(lookupJson).contains("\"total\":15300"); // customer pays 2% fee (300 paise)
    }

    @Test
    void concurrentStartAllowsExactlyOneSessionAndOneSuccessfulPaymentWithRetryAfterFailure() throws Exception {
        MerchantCreds m = createMerchant("PL Concurrency Merchant");
        LinkInfo link = createLink(m.apiKey(), 20_000, "Limited Item", "merchant", null);

        // Two browsers hit start simultaneously -> exactly 1 gets 201, 1 gets 409
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Callable<MvcResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            tasks.add(() -> {
                ready.countDown();
                go.await();
                return signedInternalPost("/internal/checkout/links/start",
                        "{\"publicId\":\"" + link.publicId() + "\"}");
            });
        }
        List<Future<MvcResult>> futures = tasks.stream().map(pool::submit).toList();
        ready.await();
        go.countDown();

        List<Integer> statuses = new ArrayList<>();
        String firstToken = null;
        for (Future<MvcResult> f : futures) {
            MvcResult r = f.get();
            statuses.add(r.getResponse().getStatus());
            if (r.getResponse().getStatus() == 201) {
                firstToken = objectMapper.readTree(r.getResponse().getContentAsString()).get("token").asString();
            }
        }
        pool.shutdown();

        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        assertThat(firstToken).isNotNull();
        Integer sessionsForLink = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM checkout_sessions WHERE payment_link_id = ?", Integer.class, link.id());
        assertThat(sessionsForLink).isEqualTo(1);

        // Start payment on that checkout session
        MvcResult pay1 = signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + firstToken + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(pay1.getResponse().getStatus()).isEqualTo(202);
        UUID firstPaymentId = jdbcTemplate.queryForObject(
                "SELECT payment_id FROM checkout_sessions WHERE payment_link_id = ?", UUID.class, link.id());
        assertThat(firstPaymentId).isNotNull();

        // Expire the checkout session while payment is STILL 'created' (unresolved): link must stay blocked!
        jdbcTemplate.update(
                "UPDATE checkout_sessions SET expires_at = ? WHERE payment_id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)), firstPaymentId);
        MvcResult whilePending = signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + link.publicId() + "\"}");
        assertThat(whilePending.getResponse().getStatus()).isEqualTo(409);
        assertThat(whilePending.getResponse().getContentAsString()).contains("PAYMENT_LINK_ATTEMPT_IN_PROGRESS");

        // Real failure allows retry -> creates a second checkout session
        jdbcTemplate.update("UPDATE payments SET status = 'failed' WHERE id = ?", firstPaymentId);
        MvcResult retryStart = signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + link.publicId() + "\"}");
        assertThat(retryStart.getResponse().getStatus()).isEqualTo(201);
        String secondToken = objectMapper.readTree(retryStart.getResponse().getContentAsString()).get("token").asString();
        assertThat(secondToken).isNotEqualTo(firstToken);

        // Pay second session and mark captured -> link becomes 'paid'; further start & deactivate return 409
        MvcResult pay2 = signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + secondToken + "\",\"method\":\"upi\",\"outcome\":\"approve\"}");
        assertThat(pay2.getResponse().getStatus()).isEqualTo(202);
        UUID secondPaymentId = jdbcTemplate.queryForObject(
                "SELECT payment_id FROM checkout_sessions WHERE token_hash = ?",
                UUID.class, CheckoutTokenGenerator.hashToken(secondToken));
        jdbcTemplate.update("UPDATE payments SET status = 'authorized' WHERE id = ?", secondPaymentId);
        jdbcTemplate.update("UPDATE payments SET status = 'captured' WHERE id = ?", secondPaymentId);

        MvcResult afterPaid = signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + link.publicId() + "\"}");
        assertThat(afterPaid.getResponse().getStatus()).isEqualTo(409);
        assertThat(afterPaid.getResponse().getContentAsString()).contains("PAYMENT_LINK_ALREADY_PAID");

        mockMvc.perform(post("/v1/payment-links/" + link.id() + "/deactivate")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_LINK_ALREADY_PAID"));

        mockMvc.perform(get("/v1/payment-links/" + link.id())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("paid"))
                .andExpect(jsonPath("$.paid_payment_id").value(secondPaymentId.toString()));
    }

    @Test
    void blockedStatesPreventNewPaymentsWhileAlreadyStartedPaymentsContinue() throws Exception {
        MerchantCreds m = createMerchant("PL Blocked States Merchant");

        // 1. Deactivated link blocks start and unpaid session pay
        LinkInfo deactivated = createLink(m.apiKey(), 1_000, "Deactivated Item", "merchant", null);
        MvcResult ds = signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + deactivated.publicId() + "\"}");
        String deactToken = objectMapper.readTree(ds.getResponse().getContentAsString()).get("token").asString();
        mockMvc.perform(post("/v1/payment-links/" + deactivated.id() + "/deactivate")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("deactivated"));
        // Unpaid open session cannot start payment after link deactivated
        MvcResult payAfterDeact = signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + deactToken + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(payAfterDeact.getResponse().getStatus()).isEqualTo(409);
        assertThat(payAfterDeact.getResponse().getContentAsString()).contains("PAYMENT_LINK_DEACTIVATED");
        // Cannot start new session either
        MvcResult startDeact = signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + deactivated.publicId() + "\"}");
        assertThat(startDeact.getResponse().getStatus()).isEqualTo(409);
        assertThat(startDeact.getResponse().getContentAsString()).contains("PAYMENT_LINK_DEACTIVATED");

        // 2. Payment already started BEFORE deactivation still replays and completes
        LinkInfo inFlightDeact = createLink(m.apiKey(), 2_000, "In-flight Deact", "merchant", null);
        String tok1 = objectMapper.readTree(signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + inFlightDeact.publicId() + "\"}").getResponse().getContentAsString()).get("token").asString();
        assertThat(signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + tok1 + "\",\"method\":\"card\",\"outcome\":\"approve\"}").getResponse().getStatus()).isEqualTo(202);
        mockMvc.perform(post("/v1/payment-links/" + inFlightDeact.id() + "/deactivate")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isOk());
        MvcResult replayDeact = signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + tok1 + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(replayDeact.getResponse().getStatus()).isEqualTo(200);
        assertThat(replayDeact.getResponse().getContentAsString()).contains("\"replayed\":true");

        // 3. Expired link blocks new start and unpaid session pay; already-started payment still replays
        LinkInfo expired = createLink(m.apiKey(), 3_000, "Expired Item", "merchant", null);
        String expTok = objectMapper.readTree(signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + expired.publicId() + "\"}").getResponse().getContentAsString()).get("token").asString();
        jdbcTemplate.update("UPDATE payment_links SET expires_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(30)), expired.id());
        MvcResult startExp = signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + expired.publicId() + "\"}");
        assertThat(startExp.getResponse().getStatus()).isEqualTo(409);
        assertThat(startExp.getResponse().getContentAsString()).contains("PAYMENT_LINK_EXPIRED");
        MvcResult payExp = signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + expTok + "\",\"method\":\"card\",\"outcome\":\"approve\"}");
        assertThat(payExp.getResponse().getStatus()).isEqualTo(409);
        assertThat(payExp.getResponse().getContentAsString()).contains("PAYMENT_LINK_EXPIRED");

        // 4. Disabled merchant returns generic 404 on lookup and start; started payment still replays
        MerchantCreds mDis = createMerchant("PL Disable Merchant");
        LinkInfo disLink = createLink(mDis.apiKey(), 4_000, "Disable Test", "merchant", null);
        LinkInfo disStarted = createLink(mDis.apiKey(), 4_500, "Started Before Disable", "merchant", null);
        String disTok = objectMapper.readTree(signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + disStarted.publicId() + "\"}").getResponse().getContentAsString()).get("token").asString();
        assertThat(signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + disTok + "\",\"method\":\"card\",\"outcome\":\"approve\"}").getResponse().getStatus()).isEqualTo(202);

        mockMvc.perform(post("/v1/admin/merchants/" + mDis.merchantId() + "/disable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());

        assertThat(signedInternalPost("/internal/checkout/links/lookup",
                "{\"publicId\":\"" + disLink.publicId() + "\"}").getResponse().getStatus()).isEqualTo(404);
        assertThat(signedInternalPost("/internal/checkout/links/start",
                "{\"publicId\":\"" + disLink.publicId() + "\"}").getResponse().getStatus()).isEqualTo(404);
        assertThat(signedInternalPost("/internal/checkout/pay",
                "{\"token\":\"" + disTok + "\",\"method\":\"card\",\"outcome\":\"approve\"}").getResponse().getStatus()).isEqualTo(200);
    }
}
