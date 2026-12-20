package com.rayspay.payments.processor;

import com.rayspay.payments.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProcessorEventControllerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static UUID seededUuid(Random rng) {
        return new UUID(rng.nextLong(), rng.nextLong());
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

    private JsonNode buildNode(String eventId, String paymentId, String type, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", eventId);
        body.put("paymentId", paymentId);
        body.put("type", type);
        if (reason != null) {
            body.put("reason", reason);
        }
        return objectMapper.valueToTree(body);
    }

    @Test
    void acceptsTenThousandSeededRandomUuidPairs() {
        Random rng = new Random(20261219L);
        for (int i = 0; i < 10_000; i++) {
            String eventId = seededUuid(rng).toString();
            String paymentId = seededUuid(rng).toString();
            JsonNode node = buildNode(eventId, paymentId, "authorization_succeeded", null);

            ProcessorEventService.ProcessorEventInput input =
                    ProcessorEventController.validatePayload(node, eventId);
            assertThat(input.eventId()).isEqualTo(UUID.fromString(eventId));
            assertThat(input.paymentId()).isEqualTo(UUID.fromString(paymentId));
        }
    }

    @Test
    void acceptsDigitOnlyUuidPairWhoseGroupsPassLuhn() {
        String eventPan16 = makeLuhnValid("453914880343646");
        String paymentPan16 = makeLuhnValid("510510510510510");
        // Format: 8-4-4-4-12 valid UUIDs whose trailing 4-12 digit groups pass Luhn
        String eventId = "00000000-0000-0000-" + eventPan16.substring(0, 4) + "-" + eventPan16.substring(4);
        String paymentId = "00000000-0000-0000-" + paymentPan16.substring(0, 4) + "-" + paymentPan16.substring(4);

        UUID expectedEvent = UUID.fromString(eventId);
        UUID expectedPayment = UUID.fromString(paymentId);

        JsonNode node = buildNode(eventId, paymentId, "authorization_succeeded", "normal reason");
        ProcessorEventService.ProcessorEventInput input =
                ProcessorEventController.validatePayload(node, eventId);

        assertThat(input.eventId()).isEqualTo(expectedEvent);
        assertThat(input.paymentId()).isEqualTo(expectedPayment);
        assertThat(input.reason()).isEqualTo("normal reason");
    }

    @Test
    void rejectsLuhnValidCardLikeStringInReasonWithoutEchoingIt() {
        String eventId = UUID.randomUUID().toString();
        String paymentId = UUID.randomUUID().toString();
        String digits = makeLuhnValid("453914880343646");
        String grouped = digits.substring(0, 4) + "-" + digits.substring(4, 8)
                + "-" + digits.substring(8, 12) + "-" + digits.substring(12);

        JsonNode node = buildNode(eventId, paymentId, "authorization_failed", "declined " + grouped);
        assertThatThrownBy(() -> ProcessorEventController.validatePayload(node, eventId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(apiEx.getCode()).isEqualTo("REAL_CARD_DATA_REJECTED");
                    assertThat(apiEx.getMessage()).doesNotContain(digits).doesNotContain(grouped);
                });
    }
}
