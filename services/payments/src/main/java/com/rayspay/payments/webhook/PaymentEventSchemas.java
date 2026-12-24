package com.rayspay.payments.webhook;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Draft-07 JSON Schemas for Rays payment lifecycle events provisioned per Hookmend source.
 * Core fields common to all five events are required; event-specific fields are optional;
 * {@code additionalProperties} is {@code true} so additive changes pass while removals or
 * type changes are quarantined by Hookmend.
 */
public final class PaymentEventSchemas {

    public static final String DRAFT_07 = "http://json-schema.org/draft-07/schema#";

    public static final List<String> EVENT_TYPES = List.of(
            "payment.created",
            "payment.authorized",
            "payment.failed",
            "payment.captured",
            "payment.refunded"
    );

    public static final List<String> CORE_REQUIRED_FIELDS = List.of(
            "event",
            "eventId",
            "paymentId",
            "merchantId",
            "amountPaise",
            "feePaise",
            "totalPaise",
            "netToMerchantPaise",
            "feePayer",
            "currency",
            "status",
            "occurredAt",
            "createdAt"
    );

    private PaymentEventSchemas() {
    }

    public static Map<String, Object> buildSchema(String eventType) {
        if (!EVENT_TYPES.contains(eventType)) {
            throw new IllegalArgumentException("Unsupported payment event type: " + eventType);
        }

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("event", Map.of("type", "string", "const", eventType));
        props.put("eventId", Map.of("type", "string"));
        props.put("paymentId", Map.of("type", "string"));
        props.put("merchantId", Map.of("type", "string"));
        props.put("amountPaise", Map.of("type", "integer"));
        props.put("feePaise", Map.of("type", "integer"));
        props.put("totalPaise", Map.of("type", "integer"));
        props.put("netToMerchantPaise", Map.of("type", "integer"));
        props.put("feePayer", Map.of("type", "string", "enum", List.of("merchant", "customer")));
        props.put("currency", Map.of("type", "string", "const", "INR"));
        String expectedStatus = switch (eventType) {
            case "payment.created" -> "created";
            case "payment.authorized" -> "authorized";
            case "payment.failed" -> "failed";
            case "payment.captured" -> "captured";
            case "payment.refunded" -> "refunded";
            default -> throw new IllegalArgumentException("Unsupported payment event type: " + eventType);
        };
        props.put("status", Map.of("type", "string", "const", expectedStatus));
        props.put("occurredAt", Map.of("type", "string"));
        props.put("createdAt", Map.of("type", "string"));

        // Event-specific optional fields
        switch (eventType) {
            case "payment.authorized" -> props.put("processorEventId", Map.of("type", "string"));
            case "payment.failed" -> {
                props.put("processorEventId", Map.of("type", "string"));
                props.put("reason", Map.of("type", "string"));
            }
            case "payment.captured" -> {
                props.put("ledgerCaptureJournalId", Map.of("type", "string"));
                // Deprecated optional legacy alias for netToMerchantPaise
                props.put("netPaise", Map.of("type", "integer"));
            }
            case "payment.refunded" -> {
                props.put("ledgerCaptureJournalId", Map.of("type", "string"));
                props.put("ledgerRefundJournalId", Map.of("type", "string"));
            }
            default -> {
                // payment.created has core fields only
            }
        }

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("$schema", DRAFT_07);
        schema.put("type", "object");
        schema.put("additionalProperties", true);
        schema.put("required", CORE_REQUIRED_FIELDS);
        schema.put("properties", props);
        return schema;
    }
}
