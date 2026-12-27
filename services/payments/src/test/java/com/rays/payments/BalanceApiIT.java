package com.rays.payments;

import com.rays.payments.auth.AdminTokenFilter;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class BalanceApiIT {

    private static final String ADMIN_TOKEN = "it-bal-admin-token-at-least-32-characters!!";
    private static final String SENSITIVE_BODY = "SENSITIVE_LEDGER_INTERNAL_ERROR_DO_NOT_LEAK";

    private static HttpServer ledgerStub;
    private static String ledgerStubUrl;
    private static final Map<UUID, Long> ACCOUNT_BALANCES = new ConcurrentHashMap<>();
    private static final List<String> REQUESTED_PATHS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger FORCED_STATUS = new AtomicInteger(0);
    private static final AtomicLong FORCED_DELAY_MS = new AtomicLong(0);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-pw");

    @BeforeAll
    static void startLedgerStub() throws IOException {
        ledgerStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ledgerStub.createContext("/api/v1/accounts/", BalanceApiIT::handleGetAccount);
        ledgerStub.setExecutor(Executors.newCachedThreadPool());
        ledgerStub.start();
        ledgerStubUrl = "http://127.0.0.1:" + ledgerStub.getAddress().getPort();
    }

    @AfterAll
    static void stopLedgerStub() {
        if (ledgerStub != null) {
            ledgerStub.stop(0);
        }
    }

    private static void handleGetAccount(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        REQUESTED_PATHS.add(path);

        long delay = FORCED_DELAY_MS.get();
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        int forced = FORCED_STATUS.get();
        if (forced >= 400) {
            byte[] err = ("{\"code\":\"UPSTREAM_ERR\",\"detail\":\"" + SENSITIVE_BODY + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(forced, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
            return;
        }

        String idPart = path.substring("/api/v1/accounts/".length());
        UUID id = UUID.fromString(idPart);
        Long balance = ACCOUNT_BALANCES.get(id);
        if (balance == null) {
            byte[] notFound = "{\"code\":\"NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, notFound.length);
            exchange.getResponseBody().write(notFound);
            exchange.close();
            return;
        }

        String body = "{\"id\":\"" + id + "\",\"code\":\"RAYSPAY-MERCHANT-TEST\","
                + "\"accountType\":\"LIABILITY\",\"currency\":\"INR\",\"balancePaise\":" + balance + "}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "it-bal-processor-secret-at-least-32-bytes!");
        registry.add("payments.checkout.internal-secret", () -> "it-bal-checkout-secret-at-least-32-bytes!!");
        registry.add("payments.simulator.shared-secret", () -> "it-bal-simulator-secret-at-least-32-bytes!");
        registry.add("payments.hookmend.admin-token", () -> "it-bal-hookmend-admin-at-least-32-chars!!!");
        registry.add("payments.hookmend.ingest-secret", () -> "it-bal-hookmend-ingest-at-least-32-bytes!!");
        registry.add("payments.ledger.base-url", () -> ledgerStubUrl);
        registry.add("payments.ledger.jwt-secret", () -> "it-bal-ledger-jwt-secret-at-least-32-bytes");
        registry.add("payments.ledger.read-timeout-ms", () -> 400);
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

    @BeforeEach
    void resetStub() {
        ACCOUNT_BALANCES.clear();
        REQUESTED_PATHS.clear();
        FORCED_STATUS.set(0);
        FORCED_DELAY_MS.set(0);
    }

    private record Merchant(UUID id, String apiKey) {
    }

    private Merchant createMerchant(String name) throws Exception {
        MvcResult res = mockMvc.perform(post("/v1/admin/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new Merchant(
                UUID.fromString(json.get("merchantId").asString()),
                json.get("apiKey").asString()
        );
    }

    @Test
    void rejectsMissingMalformedUnknownAndDisabledApiKeys() throws Exception {
        mockMvc.perform(get("/v1/balances"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer rk_test_nonexistent_key_value"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        Merchant disabled = createMerchant("Disabled Bal Merchant");
        mockMvc.perform(post("/v1/admin/merchants/" + disabled.id() + "/disable")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk());

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + disabled.apiKey()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        assertThat(REQUESTED_PATHS).isEmpty();
    }

    @Test
    void returnsZeroWithoutCallingLedgerWhenMerchantHasNoLedgerAccount() throws Exception {
        Merchant m = createMerchant("No Ledger Account Merchant");

        MvcResult res = mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantPaise").value(0))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andReturn();

        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("merchantPaise", "currency", "asOf");
        assertThat(Instant.parse(body.get("asOf").asString())).isNotNull();
        assertThat(REQUESTED_PATHS).isEmpty();
    }

    @Test
    void returnsOnlyCallingMerchantsPayableBalanceAndIsolatesMerchants() throws Exception {
        Merchant a = createMerchant("Merchant A Bal");
        Merchant b = createMerchant("Merchant B Bal");
        UUID acctA = UUID.randomUUID();
        UUID acctB = UUID.randomUUID();

        jdbcTemplate.update("UPDATE merchants SET ledger_account_id = ? WHERE id = ?", acctA, a.id());
        jdbcTemplate.update("UPDATE merchants SET ledger_account_id = ? WHERE id = ?", acctB, b.id());
        ACCOUNT_BALANCES.put(acctA, 9800L);
        ACCOUNT_BALANCES.put(acctB, 19600L);

        MvcResult resA = mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + a.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantPaise").value(9800))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andReturn();
        JsonNode jsonA = objectMapper.readTree(resA.getResponse().getContentAsString());
        assertThat(jsonA.propertyNames()).containsExactlyInAnyOrder("merchantPaise", "currency", "asOf");
        assertThat(REQUESTED_PATHS).containsExactly("/api/v1/accounts/" + acctA);

        REQUESTED_PATHS.clear();
        MvcResult resB = mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantPaise").value(19600))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andReturn();
        JsonNode jsonB = objectMapper.readTree(resB.getResponse().getContentAsString());
        assertThat(jsonB.propertyNames()).containsExactlyInAnyOrder("merchantPaise", "currency", "asOf");
        assertThat(REQUESTED_PATHS).containsExactly("/api/v1/accounts/" + acctB);
    }

    @Test
    void returns503WhenLedgerIsUnavailableOrTimesOutNeverFakeZero() throws Exception {
        Merchant m = createMerchant("Ledger Down Merchant");
        UUID acct = UUID.randomUUID();
        jdbcTemplate.update("UPDATE merchants SET ledger_account_id = ? WHERE id = ?", acct, m.id());
        ACCOUNT_BALANCES.put(acct, 9800L);

        // Upstream HTTP 500 -> 503 PAYMENT_LEDGER_UNAVAILABLE (body sentinel not leaked)
        FORCED_STATUS.set(500);
        MvcResult res500 = mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_UNAVAILABLE"))
                .andReturn();
        assertThat(res500.getResponse().getContentAsString()).doesNotContain(SENSITIVE_BODY);

        // Upstream read timeout -> 503 PAYMENT_LEDGER_UNAVAILABLE
        FORCED_STATUS.set(0);
        FORCED_DELAY_MS.set(700L);
        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_UNAVAILABLE"));
    }

    @Test
    void returns502WhenLedgerRejectsAccountLookupNeverFakeZero() throws Exception {
        Merchant m = createMerchant("Ledger Missing Account Merchant");
        UUID missingAcct = UUID.randomUUID();
        jdbcTemplate.update("UPDATE merchants SET ledger_account_id = ? WHERE id = ?", missingAcct, m.id());

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + m.apiKey()))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("PAYMENT_LEDGER_REJECTED"));
    }
}
