package com.rays.payments.checkout;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.common.RequestIdFilter;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/**
 * Internal checkout endpoints called exclusively by {@code services/checkout}.
 * Protected by HMAC-SHA256 over {@code "<timestamp>.<requestId>.<rawBody>"} using {@code CHECKOUT_INTERNAL_SECRET}.
 */
@RestController
@RequestMapping("/internal/checkout")
public class CheckoutInternalController {

    public static final String TIMESTAMP_HEADER = "X-Rayspay-Timestamp";
    public static final String REQUEST_ID_HEADER = "X-Rayspay-Request-Id";
    public static final String SIGNATURE_HEADER = "X-Rayspay-Signature";

    private static final Set<String> LOOKUP_FIELDS = Set.of("token");
    private static final Set<String> PAY_FIELDS = Set.of("token", "method", "outcome");
    private static final Set<String> LINK_FIELDS = Set.of("publicId");

    private final CheckoutInternalSecretValidator secretValidator;
    private final CheckoutInternalService internalService;
    private final PaymentLinkService paymentLinkService;
    private final ObjectMapper objectMapper;
    private final int maxBodyBytes;
    private final JsonMapper strictMapper;

    public CheckoutInternalController(
            CheckoutInternalSecretValidator secretValidator,
            CheckoutInternalService internalService,
            PaymentLinkService paymentLinkService,
            ObjectMapper objectMapper,
            PaymentsProperties properties) {
        this.secretValidator = secretValidator;
        this.internalService = internalService;
        this.paymentLinkService = paymentLinkService;
        this.objectMapper = objectMapper;
        this.maxBodyBytes = properties.getMaxBodyBytes();
        this.strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(value = "/lookup", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> lookup(HttpServletRequest request) throws IOException {
        JsonNode root = verifyAndParse(request);
        assertAllowedFields(root, LOOKUP_FIELDS);
        String token = requireValidToken(root);
        Map<String, Object> result = internalService.lookupByToken(token);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(result));
    }

    @PostMapping(value = "/pay", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> pay(HttpServletRequest request) throws IOException {
        JsonNode root = verifyAndParse(request);
        assertAllowedFields(root, PAY_FIELDS);
        String token = requireValidToken(root);
        String method = requireStringField(root, "method");
        String outcome = requireStringField(root, "outcome");
        String requestId = RequestIdFilter.resolveRequestId(request);
        Map<String, Object> result = internalService.startPayment(token, method, outcome, requestId);
        return ResponseEntity.status(Boolean.TRUE.equals(result.get("replayed")) ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(result));
    }

    @PostMapping(value = "/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> status(HttpServletRequest request) throws IOException {
        JsonNode root = verifyAndParse(request);
        assertAllowedFields(root, LOOKUP_FIELDS);
        String token = requireValidToken(root);
        Map<String, Object> result = internalService.getStatus(token);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(result));
    }

    @PostMapping(value = "/links/lookup", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> lookupLink(HttpServletRequest request) throws IOException {
        JsonNode root = verifyAndParse(request);
        assertAllowedFields(root, LINK_FIELDS);
        String publicId = requireValidPublicId(root);
        Map<String, Object> result = paymentLinkService.lookupPublic(publicId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(result));
    }

    @PostMapping(value = "/links/start", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> startLink(HttpServletRequest request) throws IOException {
        JsonNode root = verifyAndParse(request);
        assertAllowedFields(root, LINK_FIELDS);
        String publicId = requireValidPublicId(root);
        Map<String, Object> result = paymentLinkService.startCheckoutSessionForLink(publicId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(result));
    }

    private JsonNode verifyAndParse(HttpServletRequest request) throws IOException {
        String ts = request.getHeader(TIMESTAMP_HEADER);
        String reqId = request.getHeader(REQUEST_ID_HEADER);
        String sig = request.getHeader(SIGNATURE_HEADER);
        if (ts == null || ts.isBlank() || reqId == null || reqId.isBlank() || sig == null || sig.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing or invalid checkout signature");
        }
        if (!secretValidator.isTimestampFresh(ts)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Checkout timestamp out of range");
        }
        requireJsonContentType(request);
        byte[] rawBody = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (rawBody.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds " + maxBodyBytes + " bytes limit");
        }
        if (rawBody.length == 0 || !secretValidator.verifySignature(ts, reqId, rawBody, sig)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid checkout signature");
        }
        try {
            JsonNode root = strictMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body must be a JSON object");
            }
            return root;
        } catch (JacksonException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Malformed JSON request body");
        }
    }

    private void requireJsonContentType(HttpServletRequest request) {
        String ct = request.getHeader(HttpHeaders.CONTENT_TYPE);
        if (ct == null || ct.isBlank()) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "Content-Type must be application/json");
        }
        try {
            MediaType mt = MediaType.parseMediaType(ct);
            if (!MediaType.APPLICATION_JSON.isCompatibleWith(mt) || mt.isWildcardType() || mt.isWildcardSubtype()) {
                throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                        "Content-Type must be application/json");
            }
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "Content-Type must be application/json");
        }
    }

    private static void assertAllowedFields(JsonNode root, Set<String> allowed) {
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!allowed.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }
    }

    private static String requireValidToken(JsonNode root) {
        String token = requireStringField(root, "token");
        if (!CheckoutTokenGenerator.isValidFormat(token)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Checkout session not found");
        }
        return token;
    }

    private static String requireValidPublicId(JsonNode root) {
        String publicId = requireStringField(root, "publicId");
        if (!PaymentLinkPublicIdGenerator.isValidFormat(publicId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
        }
        return publicId;
    }

    private static String requireStringField(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || !node.isString() || node.asString().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", fieldName + " must be a non-empty string");
        }
        return node.asString().trim();
    }
}
