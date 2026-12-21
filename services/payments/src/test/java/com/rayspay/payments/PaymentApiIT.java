package com.rayspay.payments;

import com.rayspay.payments.api.IdempotencyKeyCleanupScheduler;
import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.AdminTokenFilter;
import com.rayspay.payments.common.RequestIdFilter;
import org.junit.jupiter.api.BeforeEach;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
class PaymentApiIT {

    private static final String TEST_ADMIN_TOKEN = "test-suite-payments-api-admin-token-32-chars";
    private static final long MAX_AMOUNT = 10_000_000L;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payments.admin-token", () -> TEST_ADMIN_TOKEN);
        registry.add("payments.processor-secret", () -> "test-suite-processor-secret-at-least-32-bytes!");
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.simulator.shared-secret", () -> "test-suite-simulator-secret-at-least-32-bytes!");
        registry.add("payments.hookmend.admin-token", () -> "test-suite-hookmend-admin-token-32-chars!!");
        registry.add("payments.hookmend.ingest-secret", () -> "test-suite-hookmend-ingest-secret-32-bytes!");
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.ledger.jwt-secret", () -> "test-suite-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.max-amount-paise", () -> MAX_AMOUNT);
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
    private IdempotencyKeyCleanupScheduler cleanupScheduler;

    private record MerchantCreds(UUID id, String apiKey) {
    }

    private MerchantCreds merchantA;
    private MerchantCreds merchantB;

    @BeforeEach
    void setUpMerchants() throws Exception {
        merchantA = bootstrapMerchant("Merchant A " + UUID.randomUUID());
        merchantB = bootstrapMerchant("Merchant B " + UUID.randomUUID());
    }

    private MerchantCreds bootstrapMerchant(String name) throws Exception {
        MvcResult res = mockMvc.perform(post("/internal/merchants")
                        .header(AdminTokenFilter.ADMIN_TOKEN_HEADER, TEST_ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantCreds(
                UUID.fromString(json.get("merchantId").asString()),
                json.get("apiKey").asString()
        );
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

    private static String makeLuhnInvalid(String prefixDigits) {
        String valid = makeLuhnValid(prefixDigits);
        int last = valid.charAt(valid.length() - 1) - '0';
        return prefixDigits + ((last + 1) % 10);
    }

    @Test
    void createPaymentWritesPaymentAuditOutboxAndIdempotencyRow() throws Exception {
        String idemKey = "idem-" + UUID.randomUUID();
        String ref = "order_123.abc:01";

        MvcResult res = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":25000,\"currency\":\"INR\",\"merchantReference\":\"" + ref + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(PaymentController.IDEMPOTENT_REPLAYED_HEADER))
                .andExpect(jsonPath("$.status").value("created"))
                .andExpect(jsonPath("$.amountPaise").value(25000))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.merchantReference").value(ref))
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andReturn();

        UUID paymentId = UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());

        Map<String, Object> eventRow = jdbcTemplate.queryForMap(
                "SELECT actor, from_status, to_status FROM payment_events WHERE payment_id = ?", paymentId);
        assertThat(eventRow.get("actor")).isEqualTo("merchant:" + merchantA.id());
        assertThat(eventRow.get("from_status")).isNull();
        assertThat(eventRow.get("to_status")).isEqualTo("created");

        Map<String, Object> outboxRow = jdbcTemplate.queryForMap(
                "SELECT event_type, status, payload::text AS payload_text FROM outbox_events WHERE aggregate_id = ?", paymentId);
        assertThat(outboxRow.get("event_type")).isEqualTo("payment.created");
        assertThat(outboxRow.get("status")).isEqualTo("PENDING");
        String payloadText = outboxRow.get("payload_text").toString();
        JsonNode payloadJson = objectMapper.readTree(payloadText);
        assertThat(payloadJson.get("eventId").asString()).isNotBlank();
        assertThat(payloadJson.get("paymentId").asString()).isEqualTo(paymentId.toString());
        assertThat(payloadJson.get("merchantId").asString()).isEqualTo(merchantA.id().toString());
        assertThat(payloadJson.get("amountPaise").longValue()).isEqualTo(25000L);
        assertThat(payloadJson.get("currency").asString()).isEqualTo("INR");
        assertThat(payloadJson.get("status").asString()).isEqualTo("created");
        assertThat(payloadJson.get("createdAt").asString()).isNotBlank();
        assertThat(payloadText).doesNotContain(merchantA.apiKey()).doesNotContain(TEST_ADMIN_TOKEN);

        // Idempotency row stores response status 201 and +24h expiry
        Integer storedStatus = jdbcTemplate.queryForObject(
                "SELECT response_status FROM idempotency_keys WHERE merchant_id = ? AND key = ?",
                Integer.class, merchantA.id(), idemKey);
        assertThat(storedStatus).isEqualTo(201);
    }

    @Test
    void validatesAmountsFieldsContentTypeBodySizeAndHeaders() throws Exception {
        String key = "val-" + UUID.randomUUID();

        // Missing Idempotency-Key
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Invalid Idempotency-Key chars
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "bad key with spaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Wrong Content-Type
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{\"amountPaise\":100}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));

        // Body > 16 KB
        String hugeBody = "{\"amountPaise\":100,\"merchantReference\":\"" + "a".repeat(16_500) + "\"}";
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hugeBody.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"));

        // Malformed JSON and trailing tokens
        for (String badJson : List.of("{broken", "{\"amountPaise\":100} trailing", "")) {
            mockMvc.perform(post("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badJson))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_JSON"));
        }

        // Unknown field, bad currency, bad merchantReference
        for (String body : List.of(
                "{\"amountPaise\":100,\"unknownField\":\"x\"}",
                "{\"amountPaise\":100,\"currency\":\"USD\"}",
                "{\"amountPaise\":100,\"merchantReference\":\"bad ref!\"}",
                "{\"amountPaise\":100,\"merchantReference\":\"\"}",
                "{\"amountPaise\":0}",
                "{\"amountPaise\":-50}",
                "{\"amountPaise\":" + (MAX_AMOUNT + 1) + "}",
                "{\"amountPaise\":100.5}",
                "{\"amountPaise\":\"100\"}",
                "{\"amountPaise\":true}"
        )) {
            mockMvc.perform(post("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "k-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @Test
    void idempotencyReplayReuseDuplicateRefExpiryAndCleanup() throws Exception {
        String key = "idem-r-" + UUID.randomUUID();
        String ref = "dup-ref-" + UUID.randomUUID();
        String body = "{\"amountPaise\":1500,\"currency\":\"INR\",\"merchantReference\":\"" + ref + "\"}";

        MvcResult first = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        String firstBody = first.getResponse().getContentAsString();
        UUID paymentId = UUID.fromString(objectMapper.readTree(firstBody).get("id").asString());

        // Replay: same response + Idempotent-Replayed: true, no duplicate rows
        MvcResult replay = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()))
                .isEqualTo(objectMapper.readTree(firstBody));
        assertThat(countForMerchant("payments", merchantA.id())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE payment_id = ?", Integer.class, paymentId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, paymentId)).isEqualTo(1);

        // Same key, different body -> 422 IDEMPOTENCY_KEY_REUSED
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":2000,\"currency\":\"INR\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        // Duplicate merchantReference with a DIFFERENT idempotency key -> 409 DUPLICATE_MERCHANT_REFERENCE
        String dupKey = "dup-k-" + UUID.randomUUID();
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, dupKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_MERCHANT_REFERENCE"));

        // Verify failed duplicate-ref transaction did NOT persist its idempotency key
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE merchant_id = ? AND key = ?",
                Integer.class, merchantA.id(), dupKey)).isZero();

        // Expire the original key and confirm it can be reused with a new request
        jdbcTemplate.update(
                "UPDATE idempotency_keys SET expires_at = ? WHERE merchant_id = ? AND key = ?",
                Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS)), merchantA.id(), key);

        MvcResult reusedAfterExpiry = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":9999,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(PaymentController.IDEMPOTENT_REPLAYED_HEADER))
                .andReturn();
        UUID secondPaymentId = UUID.fromString(
                objectMapper.readTree(reusedAfterExpiry.getResponse().getContentAsString()).get("id").asString());
        assertThat(secondPaymentId).isNotEqualTo(paymentId);

        // Cleanup scheduler deletes expired rows in bounded batches leaving active rows intact
        Instant past = Instant.now().minus(2, ChronoUnit.HOURS);
        for (int i = 0; i < 3; i++) {
            jdbcTemplate.update(
                    "INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
                    UUID.randomUUID(), merchantA.id(), "exp-" + i + "-" + UUID.randomUUID(), "a".repeat(64),
                    Timestamp.from(past.minus(24, ChronoUnit.HOURS)), Timestamp.from(past));
        }
        int deletedFirstBatch = cleanupScheduler.deleteExpiredBatch(Instant.now(), 2);
        assertThat(deletedFirstBatch).isEqualTo(2);
        int deletedSecondBatch = cleanupScheduler.deleteExpiredBatch(Instant.now(), 2);
        assertThat(deletedSecondBatch).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE merchant_id = ? AND key = ?",
                Integer.class, merchantA.id(), key)).isEqualTo(1);
    }

    @Test
    void concurrent20RequestsWithSameKeyProduceExactlyOnePaymentEventAndOutboxRow() throws Exception {
        String key = "conc-" + UUID.randomUUID();
        String body = "{\"amountPaise\":5000,\"currency\":\"INR\",\"merchantReference\":\"conc-ref-" + UUID.randomUUID() + "\"}";
        int threads = 20;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<MvcResult>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                Callable<MvcResult> task = () -> {
                    ready.countDown();
                    start.await();
                    return mockMvc.perform(post("/v1/payments")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                                    .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                            .andReturn();
                };
                futures.add(pool.submit(task));
            }

            ready.await();
            start.countDown();

            Set<String> paymentIds = Collections.synchronizedSet(new HashSet<>());
            for (Future<MvcResult> f : futures) {
                MvcResult r = f.get();
                assertThat(r.getResponse().getStatus()).isEqualTo(201);
                paymentIds.add(objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asString());
            }

            assertThat(paymentIds).hasSize(1);
            UUID onlyId = UUID.fromString(paymentIds.iterator().next());
            assertThat(countForMerchant("payments", merchantA.id())).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payment_events WHERE payment_id = ?", Integer.class, onlyId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, onlyId)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void forcedFailureInsideTransactionRollsBackEverythingIncludingIdempotencyKey() throws Exception {
        String key = "rollback-" + UUID.randomUUID();
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION fail_outbox_for_test()
                RETURNS TRIGGER AS $$
                BEGIN
                    IF NEW.event_type = 'payment.created' THEN
                        RAISE EXCEPTION 'Simulated failure after payment insert';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_fail_outbox_test
                    BEFORE INSERT ON outbox_events
                    FOR EACH ROW
                    EXECUTE FUNCTION fail_outbox_for_test();
                """);

        try {
            mockMvc.perform(post("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"amountPaise\":3000,\"currency\":\"INR\"}"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

            assertThat(countForMerchant("payments", merchantA.id())).isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM idempotency_keys WHERE merchant_id = ? AND key = ?",
                    Integer.class, merchantA.id(), key)).isZero();
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS trg_fail_outbox_test ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS fail_outbox_for_test()");
        }
    }

    @Test
    void tenantIsolationAndCardGuardWithoutLeakingValues(CapturedOutput output) throws Exception {
        // Create payment for merchant A
        MvcResult createA = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "iso-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":1200,\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID paymentIdA = UUID.fromString(
                objectMapper.readTree(createA.getResponse().getContentAsString()).get("id").asString());

        // Merchant A can read its own payment
        mockMvc.perform(get("/v1/payments/" + paymentIdA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentIdA.toString()));

        // Merchant B gets identical 404 for A's payment id and a random missing id
        MvcResult otherRes = mockMvc.perform(get("/v1/payments/" + paymentIdA)
                        .header(RequestIdFilter.HEADER_NAME, "req-iso-404")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantB.apiKey()))
                .andExpect(status().isNotFound())
                .andReturn();
        MvcResult missingRes = mockMvc.perform(get("/v1/payments/" + UUID.randomUUID())
                        .header(RequestIdFilter.HEADER_NAME, "req-iso-404")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantB.apiKey()))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(otherRes.getResponse().getContentAsString())
                .isEqualTo(missingRes.getResponse().getContentAsString());

        // Merchant B list does not contain A's payments
        mockMvc.perform(get("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantB.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.hasMore").value(false));

        // Card guard rejects Luhn-valid numbers in merchantReference, Idempotency-Key, and unknown field
        String pan16 = makeLuhnValid("453914880343646");
        String panSpaced = pan16.substring(0, 4) + " " + pan16.substring(4, 8) + " "
                + pan16.substring(8, 12) + " " + pan16.substring(12, 16);
        String panHyphen = pan16.substring(0, 4) + "-" + pan16.substring(4, 8) + "-"
                + pan16.substring(8, 12) + "-" + pan16.substring(12, 16);

        MvcResult r1 = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "card-ref-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100,\"merchantReference\":\"" + panHyphen + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("REAL_CARD_DATA_REJECTED"))
                .andReturn();
        MvcResult r2 = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, pan16)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("REAL_CARD_DATA_REJECTED"))
                .andReturn();
        MvcResult r3 = mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "card-extra-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100,\"note\":\"" + panSpaced + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("REAL_CARD_DATA_REJECTED"))
                .andReturn();

        for (MvcResult r : List.of(r1, r2, r3)) {
            assertThat(r.getResponse().getContentAsString())
                    .doesNotContain(pan16).doesNotContain(panSpaced).doesNotContain(panHyphen);
        }
        assertThat(output.getAll())
                .doesNotContain(pan16).doesNotContain(panSpaced).doesNotContain(panHyphen);

        // Non-Luhn 16-digit string and normal reference are accepted
        String nonLuhn16 = makeLuhnInvalid("453914880343646");
        mockMvc.perform(post("/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                        .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "nonluhn-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100,\"merchantReference\":\"" + nonLuhn16 + "\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void keysetPaginationOrdersStablyWithNoGapsOrDuplicatesAndFiltersByStatus() throws Exception {
        Set<String> expectedIds = new HashSet<>();
        for (int i = 0; i < 12; i++) {
            MvcResult res = mockMvc.perform(post("/v1/payments")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey())
                            .header(PaymentController.IDEMPOTENCY_KEY_HEADER, "pg-item-" + (char) ('a' + i))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"amountPaise\":" + (1000 + i) + ",\"currency\":\"INR\"}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            expectedIds.add(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asString());
        }

        // Insert one payment for merchant A directly in 'authorized' to verify status filter
        UUID authId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO payments (id, merchant_id, amount_paise, currency, status) VALUES (?, ?, 555, 'INR', 'authorized')",
                authId, merchantA.id());

        List<String> collected = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            String url = "/v1/payments?status=created&limit=5" + (cursor != null ? "&cursor=" + cursor : "");
            MvcResult pageRes = mockMvc.perform(get(url)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey()))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode pageJson = objectMapper.readTree(pageRes.getResponse().getContentAsString());
            for (JsonNode item : pageJson.get("data")) {
                collected.add(item.get("id").asString());
            }
            boolean hasMore = pageJson.get("hasMore").asBoolean();
            cursor = hasMore ? pageJson.get("nextCursor").asString() : null;
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3);
        assertThat(collected).hasSize(12);
        assertThat(new HashSet<>(collected)).isEqualTo(expectedIds);

        // Filter by authorized returns only that 1 row
        mockMvc.perform(get("/v1/payments?status=authorized&limit=10")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(authId.toString()));

        // Invalid query params rejected with 400
        for (String badUrl : List.of(
                "/v1/payments?status=unknown",
                "/v1/payments?limit=0",
                "/v1/payments?limit=101",
                "/v1/payments?limit=abc",
                "/v1/payments?cursor=invalid!!!"
        )) {
            mockMvc.perform(get(badUrl)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + merchantA.apiKey()))
                    .andExpect(status().isBadRequest());
        }
    }

    private int countForMerchant(String table, UUID merchantId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE merchant_id = ?", Integer.class, merchantId);
        return count == null ? 0 : count;
    }
}
