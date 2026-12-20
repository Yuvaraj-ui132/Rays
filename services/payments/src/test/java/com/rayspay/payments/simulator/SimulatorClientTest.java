package com.rayspay.payments.simulator;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulatorClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void failsClosedWhenSecretMissingShortOrChangeMe() {
        assertThatThrownBy(() -> new SimulatorClient("http://127.0.0.1:8082", "", 2000, 5000, objectMapper, fixedClock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new SimulatorClient("http://127.0.0.1:8082", null, 2000, 5000, objectMapper, fixedClock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new SimulatorClient("http://127.0.0.1:8082", "change-me", 2000, 5000, objectMapper, fixedClock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new SimulatorClient("http://127.0.0.1:8082", "short-under-32-bytes!", 2000, 5000, objectMapper, fixedClock))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void producesLowercaseHexHmacOverTimestampRequestIdAndRawBody() {
        String secret = "sim-client-secret-at-least-32-bytes-long-01234";
        SimulatorClient client = new SimulatorClient("http://127.0.0.1:8082", secret, 2000, 5000, objectMapper, fixedClock);
        byte[] body = "{\"paymentId\":\"1\"}".getBytes(StandardCharsets.UTF_8);
        String sig = client.sign("1700000000", "req-abc", body);
        assertThat(sig).matches("^[0-9a-f]{64}$");
        assertThat(client.sign("1700000000", "req-abc", body)).isEqualTo(sig);
        assertThat(client.sign("1700000001", "req-abc", body)).isNotEqualTo(sig);
    }
}
