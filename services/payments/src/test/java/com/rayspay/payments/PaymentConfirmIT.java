package com.rayspay.payments;

import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.AdminTokenFilter;
import com.rayspay.payments.simulator.SimulatorClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class PaymentConfirmIT {

    private static final String TEST_ADMIN_TOKEN = "confirm-it-admin-token-at-least-32-chars!!";
    private static final String TEST_SIM_SECRET = "confirm-it-simulator-secret-at-least-32-b!";

    private record CapturedCall(String timestamp, String requestId, String signature, byte[] rawBody) {
    }

    private static final List<CapturedCall> CAPTURED_CALLS = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger STUB_STATUS = new AtomicInteger(202);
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
        stubServer.createContext("/v1/authorize", PaymentConfirmIT::handleAuthorize);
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

    private static void handleAuthorize(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        CAPTURED_CALLS.add(new CapturedCall(
                exchange.getRequestHeaders().getFirst(SimulatorClient.TIMESTAMP_HEADER),
                exchange.getRequestHeaders().getFirst(SimulatorClient.REQUEST_ID_HEADER),
                exchange.getRequestHeaders().getFirst(SimulatorClient.SIGNATURE_HEADER),
                raw
        ));
        int status = STUB_STATUS.get();
        byte[] resp = (status == 202
                ? "{\"result\":\"accepted\"}"
                : "{\"code\":\"ERR\"}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> TEST_ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "confirm-it-processor-secret-at-least-32-b!");
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.ledger.jwt-secret", () -> "confirm-it-ledger-jwt-secret-at-least-32-b!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.simulator.base-url", () -> stubBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> TEST_SIM_SECRET);
        registry.add("payments.hookmend.admin-token", () -> "confirm-it-hookmend-admin-token-32-chars!!");
        registry.add("payments.hookmend.ingest-secret", () -> "confirm-it-hookmend-ingest-secret-32-bytes!");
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

    private record MerchantCreds(UUID id, String apiKey) {
    }

    @BeforeEach
    void reset() {
        CAPTURED_CALLS.clear();
        STUB_STATUS.set(202);
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Confirm Merchant " + UUID.randomUUID() + "\"}"))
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

    private static String hmacHex(String ts, String reqId, byte[] raw) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_SIM_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + reqId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(raw);
        return HexFormat.of().formatHex(mac.doFinal());
    }

    @Test
    void confirmsWithSignedRequestReplayAndScenarioValidation() throws Exception {
        MerchantCreds mA = bootstrapMerchant();
        MerchantCreds mB = bootstrapMerchant();
        UUID paymentId = createPayment(mA, 10000L);

        // Tenant isolation: merchant B gets 404
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mB.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "b-" + UUID.randomUUID()))
                .andExpect(status().isNotFound());
        assertThat(CAPTURED_CALLS).isEmpty();

        // Unknown scenario and unknown field -> 400
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "bad-sc-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"bogus\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "bad-f-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"success\",\"extra\":true}"))
                .andExpect(status().isBadRequest());
        assertThat(CAPTURED_CALLS).isEmpty();

        // Default scenario (empty body) -> 202 and payment stays "created"
        String idemKey = "confirm-" + UUID.randomUUID();
        MvcResult first = mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.paymentId").value(paymentId.toString()))
                .andExpect(jsonPath("$.status").value("created"))
                .andExpect(jsonPath("$.message").value("authorization requested"))
                .andReturn();

        assertThat(CAPTURED_CALLS).hasSize(1);
        CapturedCall call = CAPTURED_CALLS.getFirst();
        assertThat(call.timestamp()).matches("^\\d+$");
        assertThat(call.requestId()).isNotBlank();
        assertThat(call.signature()).isEqualTo(hmacHex(call.timestamp(), call.requestId(), call.rawBody()));
        JsonNode sent = objectMapper.readTree(call.rawBody());
        assertThat(sent.get("paymentId").asString()).isEqualTo(paymentId.toString());
        assertThat(sent.get("amountPaise").longValue()).isEqualTo(10000L);
        assertThat(sent.get("scenario").asString()).isEqualTo("success");

        // Replay returns stored 202 with Idempotent-Replayed: true and does NOT call simulator again
        MvcResult replay = mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey))
                .andExpect(status().isAccepted())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()))
                .isEqualTo(objectMapper.readTree(first.getResponse().getContentAsString()));
        assertThat(CAPTURED_CALLS).hasSize(1);

        // Same key with different scenario -> 422
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"testScenario\":\"insufficient_funds\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        // State rule: non-created payment returns 409 INVALID_PAYMENT_STATE
        jdbcTemplate.update("UPDATE payments SET status = 'authorized' WHERE id = ?", paymentId);
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + mA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "late-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));
    }

    @Test
    void returns503AndStoresNothingWhenSimulatorFails() throws Exception {
        MerchantCreds m = bootstrapMerchant();
        UUID paymentId = createPayment(m, 5000L);
        String key = "down-" + UUID.randomUUID();

        STUB_STATUS.set(500);
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_PROCESSOR_UNAVAILABLE"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE merchant_id = ? AND key = ?",
                Integer.class, m.id(), key)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId))
                .isEqualTo("created");

        // Once simulator recovers, retrying with the same key succeeds
        STUB_STATUS.set(202);
        mockMvc.perform(post("/v1/payments/" + paymentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key))
                .andExpect(status().isAccepted());
    }
}
