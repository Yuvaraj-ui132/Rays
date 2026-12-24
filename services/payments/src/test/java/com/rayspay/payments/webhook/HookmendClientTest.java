package com.rayspay.payments.webhook;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class HookmendClientTest {

    // Fixed synthetic vector shared with docs/WEBHOOKS.md
    private static final String VECTOR_SECRET = "synthetic-hookmend-test-secret-0123456789";
    private static final String VECTOR_TIMESTAMP_MS = "1700000000000";
    private static final String VECTOR_DELIVERY_ID = "0b5c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11";
    private static final String VECTOR_BODY = "{\"event\":\"payment.captured\",\"amountPaise\":10000}";
    private static final String VECTOR_EXPECTED_HEX =
            "12ec489d48442d54950f2dc6d0b1fb3e1702c2c08ea3bfdbe854cf6b29e1ab2e";

    @Test
    void signIngestMatchesFixedSyntheticVectorAndStdlibHmac() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(Long.parseLong(VECTOR_TIMESTAMP_MS)), ZoneOffset.UTC);
        HookmendClient client = new HookmendClient(
                "http://127.0.0.1:3000",
                "synthetic-admin-token-0123456789",
                VECTOR_SECRET,
                "RAYSPAY_INGEST_SECRET",
                1000,
                1000,
                new ObjectMapper(),
                fixedClock
        );

        byte[] rawBody = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);
        String actualHex = client.signIngest(VECTOR_TIMESTAMP_MS, VECTOR_DELIVERY_ID, rawBody);

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(VECTOR_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((VECTOR_TIMESTAMP_MS + "." + VECTOR_DELIVERY_ID + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(rawBody);
        String stdlibHex = HexFormat.of().formatHex(mac.doFinal());

        assertThat(actualHex).isEqualTo(stdlibHex);
        assertThat(actualHex).isEqualTo(VECTOR_EXPECTED_HEX);
        assertThat(VECTOR_DELIVERY_ID).matches("^[A-Za-z0-9_-]{8,128}$");
    }
}
