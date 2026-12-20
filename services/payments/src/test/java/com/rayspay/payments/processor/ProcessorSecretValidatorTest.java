package com.rayspay.payments.processor;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProcessorSecretValidatorTest {

    private static final String VALID_SECRET = "processor-secret-at-least-32-bytes-long-012345";

    @Test
    void failsClosedForMissingShortOrDefaultSecret() {
        assertThatThrownBy(() -> new ProcessorSecretValidator(""))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ProcessorSecretValidator(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ProcessorSecretValidator("change-me"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ProcessorSecretValidator("short-secret-under-32-bytes!!"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifiesHmacAndEnforcesFiveMinuteTimestampWindow() {
        Instant fixedNow = Instant.parse("2026-12-19T12:00:00Z");
        Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        ProcessorSecretValidator validator = new ProcessorSecretValidator(VALID_SECRET, fixedClock);

        assertThat(validator.isTimestampFresh(String.valueOf(fixedNow.getEpochSecond()))).isTrue();
        assertThat(validator.isTimestampFresh(String.valueOf(fixedNow.minusSeconds(300).getEpochSecond()))).isTrue();
        assertThat(validator.isTimestampFresh(String.valueOf(fixedNow.plusSeconds(300).getEpochSecond()))).isTrue();
        assertThat(validator.isTimestampFresh(String.valueOf(fixedNow.minusSeconds(301).getEpochSecond()))).isFalse();
        assertThat(validator.isTimestampFresh(String.valueOf(fixedNow.plusSeconds(301).getEpochSecond()))).isFalse();
        assertThat(validator.isTimestampFresh("not-a-number")).isFalse();

        String ts = String.valueOf(fixedNow.getEpochSecond());
        String eventId = UUID.randomUUID().toString();
        byte[] rawBody = ("{\"eventId\":\"" + eventId + "\"}").getBytes(StandardCharsets.UTF_8);
        String sig = validator.sign(ts, eventId, rawBody);

        assertThat(validator.verifySignature(ts, eventId, rawBody, sig)).isTrue();
        assertThat(validator.verifySignature(ts, eventId, rawBody, sig.toUpperCase())).isTrue();
        assertThat(validator.verifySignature(ts, eventId, "tampered".getBytes(StandardCharsets.UTF_8), sig)).isFalse();
        assertThat(validator.verifySignature(ts, eventId, rawBody, "not-hex")).isFalse();
        assertThat(validator.verifySignature(ts, UUID.randomUUID().toString(), rawBody, sig)).isFalse();
    }
}
