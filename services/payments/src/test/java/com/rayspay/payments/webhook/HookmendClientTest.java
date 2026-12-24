package com.rayspay.payments.webhook;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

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

    @Test
    void encodesSpecialCharactersInSourceAndIngestPathSegments() throws Exception {
        assertThat(HookmendClient.encodePathSegment("id/with?special#chars%here"))
                .isEqualTo("id%2Fwith%3Fspecial%23chars%25here");
        assertThat(HookmendClient.encodePathSegment("space here")).isEqualTo("space%20here");

        List<String> capturedRawUris = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            capturedRawUris.add(ex.getRequestURI().toString());
            String path = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            byte[] resp;
            int status;
            if ("POST".equals(method) && "/api/sources".equals(path)) {
                status = 409;
                resp = "{\"error\":\"SLUG_EXISTS\"}".getBytes(StandardCharsets.UTF_8);
            } else if ("GET".equals(method) && "/api/sources".equals(path)) {
                status = 200;
                UUID mid = UUID.fromString("11111111-2222-4333-8444-555555555555");
                resp = ("[{\"_id\":\"src/a?b#c%d\",\"slug\":\"m-" + mid + "\",\"active\":true}]")
                        .getBytes(StandardCharsets.UTF_8);
            } else if ("PATCH".equals(method)) {
                status = 200;
                resp = "{\"_id\":\"src/a?b#c%d\",\"slug\":\"m-11111111-2222-4333-8444-555555555555\",\"active\":true}"
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            HookmendClient client = new HookmendClient(
                    baseUrl,
                    "synthetic-admin-token-0123456789",
                    VECTOR_SECRET,
                    "RAYSPAY_INGEST_SECRET",
                    2000,
                    2000,
                    new ObjectMapper(),
                    Clock.systemUTC()
            );
            UUID merchantId = UUID.fromString("11111111-2222-4333-8444-555555555555");
            client.upsertMerchantSource(merchantId, "https://merchant.example/webhook");
            client.deactivateSource("src/a?b#c%d");

            assertThat(capturedRawUris).anyMatch(u -> u.equals("/api/sources/src%2Fa%3Fb%23c%25d"));
            assertThat(capturedRawUris.stream().filter(u -> u.equals("/api/sources/src%2Fa%3Fb%23c%25d")).count())
                    .isEqualTo(2L);
        } finally {
            server.stop(0);
        }
    }
}
