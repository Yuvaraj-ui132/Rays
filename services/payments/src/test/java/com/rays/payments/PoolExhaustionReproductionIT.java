package com.rays.payments;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.AdminTokenFilter;
import com.rays.payments.checkout.CheckoutInternalController;
import com.rays.payments.webhook.OutboxRelay;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies with a deliberately tiny DB pool (size=2, connection-timeout=1500ms) and
 * slow Hookmend / simulator stubs (2200ms) that NO outbound HTTP call holds a PostgreSQL
 * connection "idle in transaction" and that unrelated requests still return 200 OK.
 *
 * Uses a direct JDBC observer connection (outside Hikari) so inspecting pg_stat_activity
 * never consumes or deadlocks on the application pool.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class PoolExhaustionReproductionIT {

    private static final String ADMIN_TOKEN = "pool-it-admin-token-at-least-32-chars!!!!!";
    private static final String SIM_SECRET = "pool-it-simulator-secret-at-least-32-byte!";
    private static final String CHECKOUT_SECRET = "pool-it-checkout-secret-at-least-32-bytes!";
    private static final AtomicLong STUB_DELAY_MS = new AtomicLong(0L);
    private static final AtomicInteger INFLIGHT_STUB_CALLS = new AtomicInteger(0);
    private static volatile CountDownLatch STUB_ENTERED = new CountDownLatch(1);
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
        stubServer.createContext("/api/sources", PoolExhaustionReproductionIT::handleHookmendSource);
        stubServer.createContext("/api/schemas", PoolExhaustionReproductionIT::handleHookmendSchema);
        stubServer.createContext("/ingest/", PoolExhaustionReproductionIT::handleHookmendIngest);
        stubServer.createContext("/v1/authorize", PoolExhaustionReproductionIT::handleSimulatorAuthorize);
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

    @BeforeEach
    void reset() {
        STUB_DELAY_MS.set(0L);
        INFLIGHT_STUB_CALLS.set(0);
        STUB_ENTERED = new CountDownLatch(1);
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 2);
        registry.add("spring.datasource.hikari.connection-timeout", () -> 1500);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "pool-it-processor-secret-at-least-32-byte!");
        registry.add("payments.checkout.internal-secret", () -> CHECKOUT_SECRET);
        registry.add("payments.ledger.jwt-secret", () -> "pool-it-ledger-jwt-secret-at-least-32-byt!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.simulator.base-url", () -> stubBaseUrl);
        registry.add("payments.simulator.shared-secret", () -> SIM_SECRET);
        registry.add("payments.simulator.read-timeout-ms", () -> 5000);
        registry.add("payments.hookmend.base-url", () -> stubBaseUrl);
        registry.add("payments.hookmend.admin-token", () -> "pool-it-hookmend-admin-token-at-least-32!!");
        registry.add("payments.hookmend.ingest-secret", () -> "pool-it-hookmend-ingest-secret-at-least-32");
        registry.add("payments.hookmend.read-timeout-ms", () -> 5000);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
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
    private OutboxRelay outboxRelay;

    @Test
    void slowHookmendAndSimulatorMustNotHoldIdleInTransactionOrStarvePool() throws Exception {
        MerchantCreds merchant = bootstrapMerchant();
        UUID paymentForConfirm = createPayment(merchant, 1000L);
        String checkoutToken = createCheckoutSession(merchant, 2000L);

        // Register a fast endpoint so OutboxRelay and deleteEndpoint have something to call
        STUB_DELAY_MS.set(0L);
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "init-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/initial\"}"))
                .andExpect(status().isCreated());

        MerchantCreds merchant2 = bootstrapMerchant();
        MvcResult regDel = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant2.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "del-init-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/to-delete\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID deleteEndpointId = UUID.fromString(
                objectMapper.readTree(regDel.getResponse().getContentAsString()).get("id").asString());

        // Now make BOTH Hookmend and Simulator slow (2200ms > 1500ms Hikari connection-timeout)
        STUB_DELAY_MS.set(2200L);
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            // 1) OutboxRelay + Confirm in parallel saturate pool size=2 if they hold DB tx during HTTP
            STUB_ENTERED = new CountDownLatch(2);
            Future<OutboxRelay.RelayStats> relayFuture = pool.submit(() -> outboxRelay.relayOnce());
            Future<Integer> confirmFuture = pool.submit(() -> mockMvc.perform(
                            post("/v1/payments/" + paymentForConfirm + "/confirm")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant.apiKey())
                                    .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "slow-c-" + UUID.randomUUID()))
                    .andReturn().getResponse().getStatus());

            assertThat(STUB_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();
            int idleInTxRelayConfirm = countIdleInTransactionDirect();
            int unrelatedStatus1 = mockMvc.perform(get("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant.apiKey()))
                    .andReturn().getResponse().getStatus();

            System.out.println("REPRO[relay+confirm] idleInTx=" + idleInTxRelayConfirm
                    + " unrelatedGetStatus=" + unrelatedStatus1);

            relayFuture.get(10, TimeUnit.SECONDS);
            int confirmStatus = confirmFuture.get(10, TimeUnit.SECONDS);

            // 2) Webhook register + Checkout start in parallel
            STUB_ENTERED = new CountDownLatch(2);
            Future<Integer> regFuture = pool.submit(() -> mockMvc.perform(
                            post("/v1/webhook-endpoints")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant.apiKey())
                                    .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "slow-reg-" + UUID.randomUUID())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"url\":\"https://example.com/slow\"}"))
                    .andReturn().getResponse().getStatus());
            Future<Integer> checkoutFuture = pool.submit(() ->
                    signedCheckoutPost("/internal/checkout/pay",
                            "{\"token\":\"" + checkoutToken + "\",\"method\":\"card\",\"outcome\":\"approve\"}"));

            assertThat(STUB_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();
            int idleInTxRegCheckout = countIdleInTransactionDirect();
            int unrelatedStatus2 = mockMvc.perform(get("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant.apiKey()))
                    .andReturn().getResponse().getStatus();

            System.out.println("REPRO[register+checkout] idleInTx=" + idleInTxRegCheckout
                    + " unrelatedGetStatus=" + unrelatedStatus2);

            int regStatus = regFuture.get(10, TimeUnit.SECONDS);
            int checkoutStatus = checkoutFuture.get(10, TimeUnit.SECONDS);

            // 3) Webhook delete + another unrelated request (uses merchant2's still-active endpoint)
            STUB_ENTERED = new CountDownLatch(1);
            Future<Integer> delFuture = pool.submit(() -> mockMvc.perform(
                            delete("/v1/webhook-endpoints/" + deleteEndpointId)
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant2.apiKey()))
                    .andReturn().getResponse().getStatus());

            assertThat(STUB_ENTERED.await(5, TimeUnit.SECONDS)).isTrue();
            int idleInTxDelete = countIdleInTransactionDirect();
            int unrelatedStatus3 = mockMvc.perform(get("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchant.apiKey()))
                    .andReturn().getResponse().getStatus();

            System.out.println("REPRO[delete] idleInTx=" + idleInTxDelete
                    + " unrelatedGetStatus=" + unrelatedStatus3);

            int delStatus = delFuture.get(10, TimeUnit.SECONDS);

            assertThat(idleInTxRelayConfirm).as("idle in transaction during relay+confirm").isZero();
            assertThat(unrelatedStatus1).as("unrelated GET /v1/payments during relay+confirm").isEqualTo(200);
            assertThat(confirmStatus).isEqualTo(202);

            assertThat(idleInTxRegCheckout).as("idle in transaction during register+checkout").isZero();
            assertThat(unrelatedStatus2).as("unrelated GET /v1/payments during register+checkout").isEqualTo(200);
            assertThat(regStatus).isEqualTo(201);
            assertThat(checkoutStatus).isEqualTo(202);

            assertThat(idleInTxDelete).as("idle in transaction during delete").isZero();
            assertThat(unrelatedStatus3).as("unrelated GET /v1/payments during delete").isEqualTo(200);
            assertThat(delStatus).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
    }

    private int countIdleInTransactionDirect() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT COUNT(*) FROM pg_stat_activity "
                             + "WHERE datname = current_database() "
                             + "AND pid <> pg_backend_pid() "
                             + "AND state = 'idle in transaction'")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private MerchantCreds bootstrapMerchant() throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Pool Merchant " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(UUID.fromString(json.get("merchantId").asString()), json.get("apiKey").asString());
    }

    private UUID createPayment(MerchantCreds m, long amountPaise) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "p-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":" + amountPaise + ",\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());
    }

    private String createCheckoutSession(MerchantCreds m, long amountPaise) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/checkout/sessions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":" + amountPaise + ",\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String url = objectMapper.readTree(res.getResponse().getContentAsString()).get("url").asString();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private int signedCheckoutPost(String path, String rawJson) throws Exception {
        byte[] raw = rawJson.getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String reqId = UUID.randomUUID().toString();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(CHECKOUT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + "." + reqId + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(raw);
        String sig = HexFormat.of().formatHex(mac.doFinal());
        return mockMvc.perform(post(path)
                        .header(CheckoutInternalController.TIMESTAMP_HEADER, ts)
                        .header(CheckoutInternalController.REQUEST_ID_HEADER, reqId)
                        .header(CheckoutInternalController.SIGNATURE_HEADER, sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andReturn().getResponse().getStatus();
    }

    private static void sleepIfSlow() {
        long delay = STUB_DELAY_MS.get();
        if (delay > 0) {
            INFLIGHT_STUB_CALLS.incrementAndGet();
            STUB_ENTERED.countDown();
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                INFLIGHT_STUB_CALLS.decrementAndGet();
            }
        }
    }

    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();

    private static void handleHookmendSource(HttpExchange exchange) throws IOException {
        sleepIfSlow();
        String method = exchange.getRequestMethod();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String json;
        int status;
        if ("POST".equals(method)) {
            String reqSlug = "m-stub";
            try {
                reqSlug = STUB_MAPPER.readTree(raw).path("slug").asString("m-stub");
            } catch (RuntimeException ignored) {
            }
            status = 201;
            json = "{\"_id\":\"src-" + UUID.randomUUID() + "\",\"slug\":\"" + reqSlug + "\",\"active\":true}";
        } else if ("DELETE".equals(method)) {
            status = 204;
            json = "";
        } else {
            status = 200;
            json = "{\"_id\":\"src-stub\",\"slug\":\"m-stub\",\"active\":true}";
        }
        send(exchange, status, json);
    }

    private static void handleHookmendSchema(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        send(exchange, 201, "{\"ok\":true}");
    }

    private static void handleHookmendIngest(HttpExchange exchange) throws IOException {
        sleepIfSlow();
        exchange.getRequestBody().readAllBytes();
        send(exchange, 200, "{\"ok\":true}");
    }

    private static void handleSimulatorAuthorize(HttpExchange exchange) throws IOException {
        sleepIfSlow();
        exchange.getRequestBody().readAllBytes();
        send(exchange, 202, "{\"result\":\"accepted\"}");
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (status == 204) {
            exchange.sendResponseHeaders(204, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private record MerchantCreds(UUID id, String apiKey) {
    }
}
