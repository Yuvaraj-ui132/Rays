package com.rayspay.payments.processor;

import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.PaymentsProperties;
import com.rayspay.payments.common.RealCardDataGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Receives HMAC-signed authorization callbacks from the payment simulator.
 * Verifies {@code HMAC-SHA256("<timestamp>.<eventId>.<rawBody>")} against the raw bytes
 * before parsing the JSON payload.
 */
@RestController
@RequestMapping("/internal/processor-events")
public class ProcessorEventController {

    public static final String TIMESTAMP_HEADER = "X-Rayspay-Timestamp";
    public static final String SIGNATURE_HEADER = "X-Rayspay-Signature";

    private static final Pattern RAW_EVENT_ID =
            Pattern.compile("\"eventId\"\\s*:\\s*\"([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\"");
    private static final Set<String> ALLOWED_FIELDS = Set.of("eventId", "paymentId", "type", "reason");
    private static final Set<String> ALLOWED_TYPES = Set.of("authorization_succeeded", "authorization_failed");
    private static final int MAX_REASON_LENGTH = 200;

    private final ProcessorSecretValidator signatureValidator;
    private final ProcessorEventService eventService;
    private final int maxBodyBytes;
    private final JsonMapper strictMapper;

    public ProcessorEventController(
            ProcessorSecretValidator signatureValidator,
            ProcessorEventService eventService,
            PaymentsProperties properties) {
        this.signatureValidator = signatureValidator;
        this.eventService = eventService;
        this.maxBodyBytes = properties.getMaxBodyBytes();
        this.strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> receiveEvent(HttpServletRequest request) throws IOException {
        String timestamp = request.getHeader(TIMESTAMP_HEADER);
        String signature = request.getHeader(SIGNATURE_HEADER);
        if (timestamp == null || timestamp.isBlank() || signature == null || signature.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing or invalid processor signature");
        }
        if (!signatureValidator.isTimestampFresh(timestamp)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Processor timestamp out of range");
        }

        requireJsonContentType(request);

        byte[] rawBody = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (rawBody.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds " + maxBodyBytes + " bytes limit");
        }
        if (rawBody.length == 0) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid processor signature");
        }

        String rawEventId = extractRawEventId(rawBody);
        if (rawEventId == null || !signatureValidator.verifySignature(timestamp, rawEventId, rawBody, signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid processor signature");
        }

        JsonNode root = parseStrictJsonObject(rawBody);

        ProcessorEventService.ProcessorEventInput input = validatePayload(root, rawEventId);
        ProcessorEventService.ProcessorEventResult result = eventService.handleEvent(input);

        return ResponseEntity.status(result.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.bodyJson());
    }

    private static String extractRawEventId(byte[] rawBody) {
        String rawText = new String(rawBody, StandardCharsets.UTF_8);
        Matcher matcher = RAW_EVENT_ID.matcher(rawText);
        if (!matcher.find()) {
            return null;
        }
        String eventId = matcher.group(1);
        if (matcher.find()) {
            // Multiple eventId occurrences in raw body; reject before parsing.
            return null;
        }
        return eventId;
    }

    private void requireJsonContentType(HttpServletRequest request) {
        String contentType = request.getHeader(HttpHeaders.CONTENT_TYPE);
        if (contentType == null || contentType.isBlank()) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "Content-Type must be application/json");
        }
        try {
            MediaType mediaType = MediaType.parseMediaType(contentType);
            if (!MediaType.APPLICATION_JSON.isCompatibleWith(mediaType)
                    || mediaType.isWildcardType()
                    || mediaType.isWildcardSubtype()) {
                throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                        "Content-Type must be application/json");
            }
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "Content-Type must be application/json");
        }
    }

    private JsonNode parseStrictJsonObject(byte[] rawBody) {
        JsonNode root;
        try {
            root = strictMapper.readTree(rawBody);
        } catch (JacksonException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Malformed JSON request body");
        }
        if (root == null || !root.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body must be a JSON object");
        }
        return root;
    }

    static ProcessorEventService.ProcessorEventInput validatePayload(JsonNode root, String rawEventId) {
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!ALLOWED_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }

        UUID eventId = parseUuidField(root, "eventId");
        if (!eventId.toString().equalsIgnoreCase(rawEventId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid processor signature");
        }
        UUID paymentId = parseUuidField(root, "paymentId");

        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isString() || !ALLOWED_TYPES.contains(typeNode.asString())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "type must be authorization_succeeded or authorization_failed");
        }
        String type = typeNode.asString();

        String reason = null;
        JsonNode reasonNode = root.get("reason");
        if (reasonNode != null && !reasonNode.isNull()) {
            if (!reasonNode.isString()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "reason must be a string");
            }
            reason = reasonNode.asString().trim();
            if (reason.length() > MAX_REASON_LENGTH) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "reason must be at most " + MAX_REASON_LENGTH + " characters");
            }
            if (reason.isEmpty()) {
                reason = null;
            } else {
                RealCardDataGuard.assertNoCardData(reason);
            }
        }

        return new ProcessorEventService.ProcessorEventInput(eventId, paymentId, type, reason);
    }

    private static UUID parseUuidField(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || !node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", fieldName + " must be a UUID string");
        }
        try {
            return UUID.fromString(node.asString());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", fieldName + " must be a valid UUID");
        }
    }
}
