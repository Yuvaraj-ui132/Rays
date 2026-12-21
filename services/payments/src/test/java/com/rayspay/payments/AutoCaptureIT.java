package com.rayspay.payments;

import com.rayspay.payments.auth.AdminTokenFilter;
import com.rayspay.payments.checkout.CheckoutInternalController;
import com.rayspay.payments.checkout.CheckoutInternalSecretValidator;
import com.rayspay.payments.processor.ProcessorEventController;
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
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AutoCaptureIT {

    private static final String ADMIN_TOKEN = "it-ac-admin-token-at-least-32-characters!!";
    private static final String PROCESSOR_SECRET = "it-ac-processor-secret-at-least-32-bytes!!";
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
        registry.add("payments.processor-secret", () -> PROCESSOR_SECRET);
        registry.add("payments.checkout.internal-secret", () -> "it-ac-checkout-secret-at-least-32-bytes!!!");
        registry.add("payments.simulator.base-url", () -> simBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> "it-ac-simulator-secret-at-least-32-bytes!!");
        registry.add("payments.hookmend.admin-token", () -> "it-ac-hookmend-admin-at-least-32-chars!!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-ac-hookmend-ingest-at-least-32-bytes!!!");
        registry.add("payments.ledger.base-url", () -> "http://127.0.0.1:1");
        registry.add("payments.ledger.jwt-secret", () -> "it-ac-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CheckoutInternalSecretValidator checkoutValidator;

    private String hmacProcessor(String ts, String eventId, byte[] raw) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(PROCESSOR_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + eventId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(raw);
        return HexFormat.of().formatHex(mac.doFinal());
    }

    @Test
    void failedAutoCaptureLeavesCheckoutPaymentAuthorizedForManualCapture() throws Exception {
        MvcResult mRes = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"AutoCap Merchant\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String apiKey = objectMapper.readTree(mRes.getResponse().getContentAsString()).get("apiKey").asString();

        MvcResult sRes = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":10000,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode sJson = objectMapper.readTree(sRes.getResponse().getContentAsString());
        UUID sessionId = UUID.fromString(sJson.get("id").asString());
        String token = sJson.get("url").asString().substring(sJson.get("url").asString().lastIndexOf('/') + 1);

        byte[] payBody = ("{\"token\":\"" + token + "\",\"method\":\"card\",\"outcome\":\"approve\"}").getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String reqId = UUID.randomUUID().toString();
        mockMvc.perform(post("/internal/checkout/pay")
                        .header(CheckoutInternalController.TIMESTAMP_HEADER, ts)
                        .header(CheckoutInternalController.REQUEST_ID_HEADER, reqId)
                        .header(CheckoutInternalController.SIGNATURE_HEADER, checkoutValidator.sign(ts, reqId, payBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payBody))
                .andExpect(status().isAccepted());

        UUID paymentId = jdbcTemplate.queryForObject(
                "SELECT payment_id FROM checkout_sessions WHERE id = ?", UUID.class, sessionId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT capture_mode FROM payments WHERE id = ?", String.class, paymentId)).isEqualTo("automatic");

        // Trigger authorization_succeeded callback — ledger is unreachable at 127.0.0.1:1 so auto-capture fails.
        UUID evId = UUID.randomUUID();
        byte[] cbBody = objectMapper.writeValueAsBytes(Map.of(
                "eventId", evId.toString(),
                "paymentId", paymentId.toString(),
                "type", "authorization_succeeded"));
        String cbTs = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(post("/internal/processor-events")
                        .header(ProcessorEventController.TIMESTAMP_HEADER, cbTs)
                        .header(ProcessorEventController.SIGNATURE_HEADER, hmacProcessor(cbTs, evId.toString(), cbBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cbBody))
                .andExpect(status().isOk());

        // Payment must remain authorized so the merchant can capture manually.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, paymentId)).isEqualTo("authorized");
    }
}
