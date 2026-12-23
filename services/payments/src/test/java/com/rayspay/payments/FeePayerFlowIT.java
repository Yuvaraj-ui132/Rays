package com.rayspay.payments;

import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.AdminTokenFilter;
import com.rayspay.payments.processor.ProcessorEventController;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class FeePayerFlowIT {

    private static final String ADMIN_TOKEN = "it-fp-admin-token-at-least-32-characters!!";
    private static final String PROCESSOR_SECRET = "it-fp-processor-secret-at-least-32-bytes!!";
    private static final List<String> CAPTURED_JOURNALS = new ArrayList<>();
    private static HttpServer ledgerServer;
    private static String ledgerBaseUrl;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-pw");

    @BeforeAll
    static void startMockLedger() throws IOException {
        ledgerServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ledgerServer.createContext("/api/v1/accounts", exchange -> {
            byte[] resp;
            int status;
            if ("POST".equals(exchange.getRequestMethod())) {
                status = 201;
                resp = ("{\"id\":\"" + UUID.randomUUID() + "\",\"code\":\"MOCK\",\"accountType\":\"ASSET\",\"currency\":\"INR\",\"balancePaise\":0}")
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                resp = "{\"content\":[],\"last\":true}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        ledgerServer.createContext("/api/v1/journals", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            byte[] resp;
            if (path.endsWith("/reversal-requests")) {
                resp = ("{\"id\":\"" + UUID.randomUUID() + "\"}").getBytes(StandardCharsets.UTF_8);
            } else {
                CAPTURED_JOURNALS.add(new String(body, StandardCharsets.UTF_8));
                resp = ("{\"journalEntryId\":\"" + UUID.randomUUID() + "\"}").getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        ledgerServer.createContext("/api/v1/reversal-requests/", exchange -> {
            byte[] resp = ("{\"journalEntryId\":\"" + UUID.randomUUID() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        ledgerServer.start();
        ledgerBaseUrl = "http://127.0.0.1:" + ledgerServer.getAddress().getPort();
    }

    @AfterAll
    static void stopMockLedger() {
        if (ledgerServer != null) {
            ledgerServer.stop(0);
        }
    }

    @BeforeEach
    void clearJournals() {
        CAPTURED_JOURNALS.clear();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> PROCESSOR_SECRET);
        registry.add("payments.checkout.internal-secret", () -> "it-fp-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.simulator.shared-secret", () -> "it-fp-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-fp-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-fp-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.base-url", () -> ledgerBaseUrl);
        registry.add("payments.ledger.jwt-secret", () -> "it-fp-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> true);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.rate-limit.key-per-minute", () -> 5000);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private String createMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Fee Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("apiKey").asString();
    }

    private void authorize(UUID paymentId) throws Exception {
        UUID evId = UUID.randomUUID();
        byte[] raw = objectMapper.writeValueAsBytes(Map.of(
                "eventId", evId.toString(),
                "paymentId", paymentId.toString(),
                "type", "authorization_succeeded"));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(PROCESSOR_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + evId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(raw);
        String sig = HexFormat.of().formatHex(mac.doFinal());
        mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, ts)
                        .header(ProcessorEventController.SIGNATURE_HEADER, sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andExpect(status().isOk());
    }

    @Test
    void postsBalancedJournalsForMerchantPaidCustomerPaidAndZeroFee() throws Exception {
        String key = createMerchant();

        // Default omits fee_payer -> identical to merchant (10000 / 200 / 10000 / 9800)
        MvcResult defRes = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-def-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":10000,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.feePayer").value("merchant"))
                .andExpect(jsonPath("$.feePaise").value(200))
                .andExpect(jsonPath("$.totalPaise").value(10000))
                .andExpect(jsonPath("$.netToMerchantPaise").value(9800))
                .andReturn();
        UUID defId = UUID.fromString(objectMapper.readTree(defRes.getResponse().getContentAsString()).get("id").asString());
        authorize(defId);
        mockMvc.perform(post("/v1/payments/" + defId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-def-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPaise").value(10000))
                .andExpect(jsonPath("$.netToMerchantPaise").value(9800))
                .andExpect(jsonPath("$.feePaise").value(200));

        JsonNode j1 = objectMapper.readTree(CAPTURED_JOURNALS.get(0));
        assertThat(j1.get("postings")).hasSize(3);
        assertThat(j1.get("postings").get(0).get("amountPaise").asLong()).isEqualTo(10000L);
        assertThat(j1.get("postings").get(1).get("amountPaise").asLong()).isEqualTo(9800L);
        assertThat(j1.get("postings").get(2).get("amountPaise").asLong()).isEqualTo(200L);

        // Customer-paid (10000 -> total 10200, merchant 10000, fee 200)
        MvcResult custRes = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-cust-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":10000,\"currency\":\"INR\",\"fee_payer\":\"customer\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.feePayer").value("customer"))
                .andExpect(jsonPath("$.feePaise").value(200))
                .andExpect(jsonPath("$.totalPaise").value(10200))
                .andExpect(jsonPath("$.netToMerchantPaise").value(10000))
                .andReturn();
        UUID custId = UUID.fromString(objectMapper.readTree(custRes.getResponse().getContentAsString()).get("id").asString());
        authorize(custId);
        mockMvc.perform(post("/v1/payments/" + custId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-cust-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPaise").value(10200))
                .andExpect(jsonPath("$.netToMerchantPaise").value(10000))
                .andExpect(jsonPath("$.feePaise").value(200));

        JsonNode j2 = objectMapper.readTree(CAPTURED_JOURNALS.get(1));
        assertThat(j2.get("postings")).hasSize(3);
        assertThat(j2.get("postings").get(0).get("amountPaise").asLong()).isEqualTo(10200L);
        assertThat(j2.get("postings").get(1).get("amountPaise").asLong()).isEqualTo(10000L);
        assertThat(j2.get("postings").get(2).get("amountPaise").asLong()).isEqualTo(200L);

        // Refund returns full customer-paid total
        mockMvc.perform(post("/v1/payments/" + custId + "/refunds")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-cust-ref-" + UUID.randomUUID()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalPaise").value(10200))
                .andExpect(jsonPath("$.feePayer").value("customer"));

        // Tiny amount (fee == 0 -> 2-leg journal)
        MvcResult tinyRes = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-tiny-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":24,\"currency\":\"INR\",\"fee_payer\":\"customer\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.feePaise").value(0))
                .andExpect(jsonPath("$.totalPaise").value(24))
                .andReturn();
        UUID tinyId = UUID.fromString(objectMapper.readTree(tinyRes.getResponse().getContentAsString()).get("id").asString());
        authorize(tinyId);
        mockMvc.perform(post("/v1/payments/" + tinyId + "/capture")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-tiny-cap-" + UUID.randomUUID()))
                .andExpect(status().isOk());

        JsonNode j3 = objectMapper.readTree(CAPTURED_JOURNALS.get(2));
        assertThat(j3.get("postings")).hasSize(2);

        // Reject invalid fee_payer
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "fp-bad-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":1000,\"currency\":\"INR\",\"fee_payer\":\"other\"}"))
                .andExpect(status().isBadRequest());
    }
}
