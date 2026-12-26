package com.rays.payments.common;

import com.rays.payments.auth.AdminTokenValidator;
import com.rays.payments.checkout.CheckoutInternalSecretValidator;
import com.rays.payments.ledger.LedgerJwtSigner;
import com.rays.payments.processor.ProcessorSecretValidator;
import com.rays.payments.simulator.SimulatorClient;
import com.rays.payments.webhook.HookmendClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretValidatorTest {

    private static final String VALID = "a9f3c1e7b2d4068591a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "short-secret-under-32-bytes!!!!",
            "change-me",
            "CHANGE-ME",
            "Change-Me",
            "replace_with_random_db_password",
            "replace_with_at_least_32_byte_random_jwt_secret",
            "replace_with_distinct_at_least_32_byte_audit_hmac_secret",
            "replace_with_random_payments_db_password",
            "replace_with_at_least_24_char_random_admin_token",
            "replace_with_at_least_32_byte_random_processor_secret",
            "replace_with_same_value_as_JWT_SECRET",
            "replace_with_at_least_24_char_random_hookmend_admin_token",
            "replace_with_at_least_32_byte_random_hookmend_ingest_secret",
            "replace_with_at_least_32_byte_random_simulator_secret",
            "replace_with_at_least_32_byte_random_checkout_internal_secret",
            "REPLACE_WITH_UPPERCASE_PREFIX_AT_LEAST_32_BYTES_LONG",
            "this-is-an-EXAMPLE-secret-value-at-least-32-bytes-long",
            "this-is-a-PLACEHOLDER-secret-value-at-least-32-bytes-long"
    })
    void rejectsWeakDefaultsAndPlaceholdersWithoutEchoingValue(String badValue) {
        assertThatThrownBy(() -> SecretValidator.requireStrongSecret("MY_TEST_SECRET", badValue))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("MY_TEST_SECRET");
                    if (!badValue.isBlank()) {
                        assertThat(ex.getMessage()).doesNotContain(badValue);
                    }
                });
    }

    @Test
    void rejectsEnvExamplePlaceholdersAcrossAllStartupValidators() {
        assertThatThrownBy(() -> new AdminTokenValidator("replace_with_at_least_24_char_random_admin_token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PAYMENTS_ADMIN_TOKEN")
                .hasMessageNotContaining("replace_with_at_least_24_char_random_admin_token");

        assertThatThrownBy(() -> new CheckoutInternalSecretValidator(
                "replace_with_at_least_32_byte_random_checkout_internal_secret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHECKOUT_INTERNAL_SECRET")
                .hasMessageNotContaining("replace_with_at_least_32_byte_random_checkout_internal_secret");

        assertThatThrownBy(() -> new LedgerJwtSigner(
                "replace_with_at_least_32_byte_random_jwt_secret", "ledgerguard", MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LEDGER_JWT_SECRET")
                .hasMessageNotContaining("replace_with_at_least_32_byte_random_jwt_secret");

        assertThatThrownBy(() -> new LedgerJwtSigner("CHANGE-ME", "ledgerguard", MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LEDGER_JWT_SECRET");

        assertThatThrownBy(() -> new ProcessorSecretValidator(
                "replace_with_at_least_32_byte_random_processor_secret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PAYMENTS_PROCESSOR_SECRET")
                .hasMessageNotContaining("replace_with_at_least_32_byte_random_processor_secret");

        assertThatThrownBy(() -> new SimulatorClient(
                new PaymentsProperties(),
                "replace_with_at_least_32_byte_random_simulator_secret",
                MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SIMULATOR_SHARED_SECRET")
                .hasMessageNotContaining("replace_with_at_least_32_byte_random_simulator_secret");

        assertThatThrownBy(() -> new HookmendClient(
                new PaymentsProperties(),
                "replace_with_at_least_24_char_random_hookmend_admin_token",
                VALID,
                MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HOOKMEND_ADMIN_TOKEN")
                .hasMessageNotContaining("replace_with_at_least_24_char_random_hookmend_admin_token");

        assertThatThrownBy(() -> new HookmendClient(
                new PaymentsProperties(),
                VALID,
                "replace_with_at_least_32_byte_random_hookmend_ingest_secret",
                MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HOOKMEND_INGEST_SECRET")
                .hasMessageNotContaining("replace_with_at_least_32_byte_random_hookmend_ingest_secret");

        // Valid synthetic secret passes every validator
        assertThat(SecretValidator.requireStrongSecret("MY_TEST_SECRET", VALID)).isEqualTo(VALID);
        assertThat(new CheckoutInternalSecretValidator(VALID).verifySignature("1", "r", new byte[]{1}, "bad"))
                .isFalse();
        assertThat(new LedgerJwtSigner(VALID, "ledgerguard", MAPPER).mintToken("sub", java.util.List.of("INGESTION")))
                .contains(".");
        assertThat(new ProcessorSecretValidator(VALID).isTimestampFresh("bad")).isFalse();
        assertThat(new AdminTokenValidator(VALID).isValid(VALID)).isTrue();
        assertThat(FIXED_CLOCK.instant()).isNotNull();
    }
}
