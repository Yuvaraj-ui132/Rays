package com.rayspay.payments.api;

import com.rayspay.payments.auth.MerchantApiKeyFilter;
import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.PaymentsProperties;
import com.rayspay.payments.common.RealCardDataGuard;
import com.rayspay.payments.common.RequestIdFilter;
import com.rayspay.payments.domain.PaymentStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed";

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.:-]{1,128}$");
    private static final Set<String> ALLOWED_CREATE_FIELDS = Set.of("amountPaise", "currency", "merchantReference", "fee_payer");
    private static final Set<String> ALLOWED_FEE_PAYERS = Set.of("merchant", "customer");
    private static final Set<String> ALLOWED_CONFIRM_FIELDS = Set.of("testScenario");
    private static final Set<String> ALLOWED_SCENARIOS = Set.of(
            "success", "insufficient_funds", "bank_timeout",
            "late_callback", "duplicate_callback", "out_of_order", "random");
    private static final String DEFAULT_SCENARIO = "success";
    private static final String DEFAULT_CURRENCY = "INR";
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final PaymentApiService paymentApiService;
    private final long maxAmountPaise;
    private final int maxBodyBytes;
    private final JsonMapper strictMapper;

    public PaymentController(PaymentApiService paymentApiService, PaymentsProperties properties) {
        this.paymentApiService = paymentApiService;
        this.maxAmountPaise = properties.getMaxAmountPaise();
        this.maxBodyBytes = properties.getMaxBodyBytes();
        this.strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> createPayment(HttpServletRequest request) throws IOException {
        UUID merchantId = requireMerchantId(request);
        requireJsonContentType(request);

        byte[] rawBody = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (rawBody.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds " + maxBodyBytes + " bytes limit");
        }
        if (rawBody.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Request body must be valid JSON");
        }

        String idempotencyKey = validateIdempotencyKey(request.getHeader(IDEMPOTENCY_KEY_HEADER));
        JsonNode root = parseStrictJsonObject(rawBody);

        // Scan every string field in the request body (even unknown fields) without echoing values.
        RealCardDataGuard.assertNoCardData(root);

        CreatePaymentInput input = validateCreatePayload(root);
        PaymentApiService.CreatePaymentResult result = paymentApiService.createPayment(merchantId, idempotencyKey, input);

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status())
                .contentType(MediaType.APPLICATION_JSON);
        if (result.replayed()) {
            builder.header(IDEMPOTENT_REPLAYED_HEADER, "true");
        }
        return builder.body(result.bodyJson());
    }

    @PostMapping(value = "/{id}/confirm", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> confirmPayment(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        UUID merchantId = requireMerchantId(request);
        String idempotencyKey = validateIdempotencyKey(request.getHeader(IDEMPOTENCY_KEY_HEADER));
        String scenario = parseOptionalConfirmScenario(request);
        String requestId = RequestIdFilter.resolveRequestId(request);

        PaymentApiService.CreatePaymentResult result =
                paymentApiService.confirmPayment(merchantId, id, idempotencyKey, scenario, requestId);
        return toJsonResponse(result);
    }

    @PostMapping(value = "/{id}/capture", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> capturePayment(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        UUID merchantId = requireMerchantId(request);
        String idempotencyKey = validateIdempotencyKey(request.getHeader(IDEMPOTENCY_KEY_HEADER));
        validateEmptyOrEmptyObjectBody(request);

        PaymentApiService.CreatePaymentResult result = paymentApiService.capturePayment(merchantId, id, idempotencyKey);
        return toJsonResponse(result);
    }

    @PostMapping(value = "/{id}/refunds", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> refundPayment(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        UUID merchantId = requireMerchantId(request);
        String idempotencyKey = validateIdempotencyKey(request.getHeader(IDEMPOTENCY_KEY_HEADER));
        validateEmptyOrEmptyObjectBody(request);

        PaymentApiService.CreatePaymentResult result = paymentApiService.refundPayment(merchantId, id, idempotencyKey);
        return toJsonResponse(result);
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public PaymentResponse getPayment(@PathVariable UUID id, HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        return paymentApiService.getPayment(merchantId, id);
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public PaymentPageResponse listPayments(
            @RequestParam(value = "status", required = false) String statusParam,
            @RequestParam(value = "limit", required = false) String limitParam,
            @RequestParam(value = "cursor", required = false) String cursorParam,
            HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        PaymentStatus statusFilter = parseStatusFilter(statusParam);
        int limit = parseLimit(limitParam);
        PaymentCursor cursor = (cursorParam == null || cursorParam.isBlank())
                ? null
                : PaymentCursor.decode(cursorParam.trim());
        return paymentApiService.listPayments(merchantId, statusFilter, limit, cursor);
    }

    private ResponseEntity<String> toJsonResponse(PaymentApiService.CreatePaymentResult result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status())
                .contentType(MediaType.APPLICATION_JSON);
        if (result.replayed()) {
            builder.header(IDEMPOTENT_REPLAYED_HEADER, "true");
        }
        return builder.body(result.bodyJson());
    }

    private String parseOptionalConfirmScenario(HttpServletRequest request) throws IOException {
        byte[] rawBody = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (rawBody.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds " + maxBodyBytes + " bytes limit");
        }
        if (rawBody.length == 0) {
            return DEFAULT_SCENARIO;
        }
        String trimmed = new String(rawBody, java.nio.charset.StandardCharsets.UTF_8).trim();
        if (trimmed.isEmpty()) {
            return DEFAULT_SCENARIO;
        }
        requireJsonContentType(request);
        JsonNode root = parseStrictJsonObject(rawBody);
        RealCardDataGuard.assertNoCardData(root);
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!ALLOWED_CONFIRM_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }
        JsonNode scenarioNode = root.get("testScenario");
        if (scenarioNode == null || scenarioNode.isNull()) {
            return DEFAULT_SCENARIO;
        }
        if (!scenarioNode.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "testScenario must be a string");
        }
        String scenario = scenarioNode.asString().trim();
        if (!ALLOWED_SCENARIOS.contains(scenario)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Unknown testScenario value");
        }
        return scenario;
    }

    private void validateEmptyOrEmptyObjectBody(HttpServletRequest request) throws IOException {
        byte[] rawBody = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (rawBody.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds " + maxBodyBytes + " bytes limit");
        }
        if (rawBody.length == 0) {
            return;
        }
        String trimmed = new String(rawBody, java.nio.charset.StandardCharsets.UTF_8).trim();
        if (trimmed.isEmpty()) {
            return;
        }
        requireJsonContentType(request);
        JsonNode root = parseStrictJsonObject(rawBody);
        RealCardDataGuard.assertNoCardData(root);
        if (!root.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Unknown field in request body");
        }
    }

    private UUID requireMerchantId(HttpServletRequest request) {
        Object attr = request.getAttribute(MerchantApiKeyFilter.MERCHANT_ID_ATTR);
        if (attr instanceof UUID merchantId) {
            return merchantId;
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing API key");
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

    private String validateIdempotencyKey(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key header is required");
        }
        String trimmed = headerValue.trim();
        RealCardDataGuard.assertNoCardDataForIdempotencyKey(trimmed);
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters matching [A-Za-z0-9_.:-]");
        }
        return trimmed;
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

    private CreatePaymentInput validateCreatePayload(JsonNode root) {
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!ALLOWED_CREATE_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }

        JsonNode amountNode = root.get("amountPaise");
        if (amountNode == null || amountNode.isNull() || !amountNode.isIntegralNumber() || !amountNode.canConvertToLong()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "amountPaise must be a positive integer");
        }
        long amountPaise = amountNode.longValue();
        if (amountPaise <= 0 || amountPaise > maxAmountPaise) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "amountPaise must be between 1 and " + maxAmountPaise);
        }

        String currency = DEFAULT_CURRENCY;
        JsonNode currencyNode = root.get("currency");
        if (currencyNode != null && !currencyNode.isNull()) {
            if (!currencyNode.isString() || !DEFAULT_CURRENCY.equals(currencyNode.asString())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "currency must be INR");
            }
            currency = currencyNode.asString();
        }

        String merchantReference = null;
        JsonNode refNode = root.get("merchantReference");
        if (refNode != null && !refNode.isNull()) {
            if (!refNode.isString() || !SAFE_IDENTIFIER.matcher(refNode.asString()).matches()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "merchantReference must be 1 to 128 characters matching [A-Za-z0-9_.:-]");
            }
            merchantReference = refNode.asString();
        }

        String feePayer = "merchant";
        JsonNode feePayerNode = root.get("fee_payer");
        if (feePayerNode != null && !feePayerNode.isNull()) {
            if (!feePayerNode.isString() || !ALLOWED_FEE_PAYERS.contains(feePayerNode.asString())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "fee_payer must be merchant or customer");
            }
            feePayer = feePayerNode.asString();
        }

        return new CreatePaymentInput(amountPaise, currency, merchantReference, feePayer);
    }

    private PaymentStatus parseStatusFilter(String statusParam) {
        if (statusParam == null || statusParam.isBlank()) {
            return null;
        }
        try {
            return PaymentStatus.fromDbValue(statusParam.trim());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid status filter");
        }
    }

    private int parseLimit(String limitParam) {
        if (limitParam == null || limitParam.isBlank()) {
            return DEFAULT_LIMIT;
        }
        try {
            int limit = Integer.parseInt(limitParam.trim());
            if (limit < 1 || limit > MAX_LIMIT) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "limit must be between 1 and " + MAX_LIMIT);
            }
            return limit;
        } catch (NumberFormatException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "limit must be an integer between 1 and " + MAX_LIMIT);
        }
    }
}
