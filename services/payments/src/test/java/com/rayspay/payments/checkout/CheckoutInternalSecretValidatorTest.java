package com.rayspay.payments.checkout;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CheckoutInternalSecretValidatorTest {

    private static final String VALID_SECRET = "test-checkout-internal-secret-32-bytes-ok!!";

    @Test
    void failsClosedOnMissingDefaultOrShortSecret() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1700000000L), ZoneOffset.UTC);
        assertThatThrownBy(() -> new CheckoutInternalSecretValidator("", clock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CheckoutInternalSecretValidator("change-me", clock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CheckoutInternalSecretValidator("too-short", clock))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifiesFreshTimestampAndConstantTimeHmacSignature() {
        Instant now = Instant.ofEpochSecond(1700000000L);
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        CheckoutInternalSecretValidator validator = new CheckoutInternalSecretValidator(VALID_SECRET, clock);

        byte[] body = "{\"token\":\"abc\"}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(now.getEpochSecond());
        String sig = validator.sign(ts, "req-1", body);

        assertThat(validator.isTimestampFresh(ts)).isTrue();
        assertThat(validator.isTimestampFresh(String.valueOf(now.minusSeconds(301).getEpochSecond()))).isFalse();
        assertThat(validator.verifySignature(ts, "req-1", body, sig)).isTrue();
        assertThat(validator.verifySignature(ts, "req-2", body, sig)).isFalse();
        assertThat(validator.verifySignature(ts, "req-1", "{}".getBytes(StandardCharsets.UTF_8), sig)).isFalse();
        assertThat(validator.verifySignature(ts, "req-1", body, "not-hex")).isFalse();
    }
}
