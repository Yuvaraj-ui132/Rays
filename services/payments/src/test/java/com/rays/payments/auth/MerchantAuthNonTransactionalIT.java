package com.rays.payments.auth;

import com.rays.payments.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves that bcrypt hashing (signup) and verification (login) never hold a PostgreSQL connection
 * in {@code idle in transaction}, and that concurrent duplicate signups stay atomic and return 409.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MerchantAuthNonTransactionalIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("rayspay_payments_test")
            .withUsername("rayspay_payments")
            .withPassword("test-db-password");

    private static final AtomicInteger ENCODE_CALLS = new AtomicInteger(0);
    private static final AtomicInteger MATCHES_CALLS = new AtomicInteger(0);
    private static final AtomicInteger IDLE_IN_TX_DURING_ENCODE = new AtomicInteger(-1);
    private static final AtomicInteger IDLE_IN_TX_DURING_MATCHES = new AtomicInteger(-1);
    private static final AtomicReference<CountDownLatch> RACE_BARRIER = new AtomicReference<>();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 4);
        registry.add("payments.admin-token", () -> "test-suite-auth-notx-admin-token-32-chars!!");
        registry.add("payments.processor-secret", () -> "test-suite-processor-secret-at-least-32-bytes!");
        registry.add("payments.checkout.internal-secret", () -> "it-checkout-internal-secret-at-least-32-b!");
        registry.add("payments.simulator.shared-secret", () -> "test-suite-simulator-secret-at-least-32-bytes!");
        registry.add("payments.hookmend.admin-token", () -> "test-suite-hookmend-admin-token-32-chars!!");
        registry.add("payments.hookmend.ingest-secret", () -> "test-suite-hookmend-ingest-secret-32-bytes!");
        registry.add("payments.ledger.jwt-secret", () -> "test-suite-ledger-jwt-secret-at-least-32-bytes!");
        registry.add("payments.ledger.bootstrap-on-startup", () -> false);
        registry.add("payments.outbox-relay.enabled", () -> false);
        registry.add("payments.webhook-sync.enabled", () -> false);
        registry.add("payments.auth-dispatch.enabled", () -> false);
        registry.add("payments.ledger-ops.enabled", () -> false);
        registry.add("payments.idempotency.cleanup-enabled", () -> false);
        registry.add("payments.rate-limit.ip-per-minute", () -> 5000);
        registry.add("payments.auth.signup-enabled", () -> true);
        registry.add("payments.auth.bcrypt-strength", () -> 10);
        registry.add("payments.auth.signup-ip-per-minute", () -> 100);
        registry.add("payments.auth.login-ip-per-minute", () -> 100);
        registry.add("payments.auth.login-email-per-minute", () -> 100);
    }

    @TestConfiguration
    static class SpyPasswordEncoderConfig {
        @Bean
        @Primary
        PasswordEncoder spyPasswordEncoder() {
            BCryptPasswordEncoder delegate = new BCryptPasswordEncoder(10);
            return new PasswordEncoder() {
                @Override
                public String encode(CharSequence rawPassword) {
                    ENCODE_CALLS.incrementAndGet();
                    IDLE_IN_TX_DURING_ENCODE.set(countIdleInTransaction());
                    CountDownLatch barrier = RACE_BARRIER.get();
                    if (barrier != null) {
                        barrier.countDown();
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return delegate.encode(rawPassword);
                }

                @Override
                public boolean matches(CharSequence rawPassword, String encodedPassword) {
                    MATCHES_CALLS.incrementAndGet();
                    IDLE_IN_TX_DURING_MATCHES.set(countIdleInTransaction());
                    return delegate.matches(rawPassword, encodedPassword);
                }
            };
        }
    }

    private static int countIdleInTransaction() {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND state = 'idle in transaction'")) {
            return rs.next() ? rs.getInt(1) : -1;
        } catch (Exception ex) {
            throw new RuntimeException("Failed to query pg_stat_activity", ex);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MerchantSessionService sessionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void noConnectionIsIdleInTransactionDuringSignupAndLoginBcrypt() throws Exception {
        ENCODE_CALLS.set(0);
        MATCHES_CALLS.set(0);
        IDLE_IN_TX_DURING_ENCODE.set(-1);
        IDLE_IN_TX_DURING_MATCHES.set(-1);
        RACE_BARRIER.set(null);

        String email = "notx-" + UUID.randomUUID() + "@example.com";
        String password = "non-tx-bcrypt-password-123";

        // Signup hashes outside any DB transaction
        mockMvc.perform(post("/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessName\":\"NoTx Store\",\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sessionToken").isString());

        assertThat(ENCODE_CALLS.get()).isGreaterThanOrEqualTo(1);
        assertThat(IDLE_IN_TX_DURING_ENCODE.get())
                .as("No PostgreSQL connection may be idle in transaction while bcrypt encoding during signup")
                .isZero();

        // Login (valid password) verifies outside any DB transaction
        mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionToken").isString());

        assertThat(MATCHES_CALLS.get()).isGreaterThanOrEqualTo(1);
        assertThat(IDLE_IN_TX_DURING_MATCHES.get())
                .as("No PostgreSQL connection may be idle in transaction while bcrypt matching during login")
                .isZero();

        // Login (unknown email dummy hash) also verifies outside any DB transaction
        IDLE_IN_TX_DURING_MATCHES.set(-1);
        mockMvc.perform(post("/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"missing-" + UUID.randomUUID() + "@example.com\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        assertThat(IDLE_IN_TX_DURING_MATCHES.get())
                .as("No PostgreSQL connection may be idle in transaction while running dummy bcrypt check")
                .isZero();
    }

    @Test
    void concurrentDuplicateSignupStaysAtomicAndReturns409() throws Exception {
        String email = "race-" + UUID.randomUUID() + "@example.com";
        Integer merchantsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchants", Integer.class);
        Integer usersBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchant_users", Integer.class);
        Integer sessionsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchant_sessions", Integer.class);

        // Force both signups to pass the pre-check and hash simultaneously before entering the write TX.
        RACE_BARRIER.set(new CountDownLatch(2));
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> f1 = pool.submit(() -> runSignupForRace("Race Co A", email, "race-password-12345"));
            Future<String> f2 = pool.submit(() -> runSignupForRace("Race Co B", email.toUpperCase(), "race-password-67890"));
            String r1 = f1.get(15, TimeUnit.SECONDS);
            String r2 = f2.get(15, TimeUnit.SECONDS);
            assertThat(java.util.List.of(r1, r2)).containsExactlyInAnyOrder("201", "409");
        } finally {
            RACE_BARRIER.set(null);
        }

        Integer merchantsAfter = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchants", Integer.class);
        Integer usersAfter = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchant_users", Integer.class);
        Integer sessionsAfter = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchant_sessions", Integer.class);

        // Exactly ONE merchant, ONE user, and ONE session persisted (losing TX rolled back completely).
        assertThat(merchantsAfter - merchantsBefore).isEqualTo(1);
        assertThat(usersAfter - usersBefore).isEqualTo(1);
        assertThat(sessionsAfter - sessionsBefore).isEqualTo(1);
    }

    private String runSignupForRace(String name, String email, String password) {
        try {
            sessionService.signup(name, email, password);
            return "201";
        } catch (ApiException ex) {
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(ex.getCode()).isEqualTo("EMAIL_ALREADY_EXISTS");
            return "409";
        }
    }
}
