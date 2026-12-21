package com.rayspay.payments.checkout;

import com.rayspay.payments.api.PaymentController;
import com.rayspay.payments.auth.MerchantApiKeyFilter;
import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.PaymentsProperties;
import com.rayspay.payments.common.RealCardDataGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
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
@RequestMapping("/v1/checkout/sessions")
public class CheckoutSessionController {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.:-]{1,128}$");
    private static final Pattern SAFE_CLIENT_REF = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");
    private static final Set<String> ALLOWED_FIELDS = Set.of(
            "amount", "currency", "success_url", "cancel_url", "client_reference", "fee_payer");
    private static final Set<String> ALLOWED_FEE_PAYERS = Set.of("merchant", "customer");

    private final CheckoutSessionService sessionService;
    private final long minAmountPaise;
    private final long maxAmountPaise;
    private final int maxBodyBytes;
    private final JsonMapper strictMapper;

    public CheckoutSessionController(CheckoutSessionService sessionService, PaymentsProperties properties) {
        this.sessionService = sessionService;
        this.minAmountPaise = Math.max(1L, properties.getCheckout().getMinAmountPaise());
        this.maxAmountPaise = properties.getMaxAmountPaise();
        this.maxBodyBytes = properties.getMaxBodyBytes();
        this.strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> createSession(HttpServletRequest request) throws IOException {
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

        String idempotencyKey = validateOptionalIdempotencyKey(
                request.getHeader(PaymentController.IDEMPOTENCY_KEY_HEADER));
        JsonNode root = parseStrictJsonObject(rawBody);
        RealCardDataGuard.assertNoCardData(root);

        CheckoutSessionService.CreateSessionInput input = validateCreatePayload(root);
        CheckoutSessionService.SessionResult result =
                sessionService.createSession(merchantId, idempotencyKey, input);

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status())
                .contentType(MediaType.APPLICATION_JSON);
        if (result.replayed()) {
            builder.header(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true");
        }
        return builder.body(result.bodyJson());
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public CheckoutSessionService.CheckoutSessionStatusResponse getSession(
            @PathVariable UUID id,
            HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        return sessionService.getSession(merchantId, id);
    }

    private CheckoutSessionService.CreateSessionInput validateCreatePayload(JsonNode root) {
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!ALLOWED_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }

        JsonNode amountNode = root.get("amount");
        if (amountNode == null || amountNode.isNull() || !amountNode.isIntegralNumber() || !amountNode.canConvertToLong()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "amount must be a positive integer in paise");
        }
        long amountPaise = amountNode.longValue();
        if (amountPaise < minAmountPaise || amountPaise > maxAmountPaise) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "amount must be between " + minAmountPaise + " and " + maxAmountPaise + " paise");
        }

        String currency = "INR";
        JsonNode currencyNode = root.get("currency");
        if (currencyNode != null && !currencyNode.isNull()) {
            if (!currencyNode.isString() || !"INR".equals(currencyNode.asString())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "currency must be INR");
            }
            currency = currencyNode.asString();
        }

        String successUrl = validateOptionalUrlField(root, "success_url");
        String cancelUrl = validateOptionalUrlField(root, "cancel_url");

        String clientReference = null;
        JsonNode refNode = root.get("client_reference");
        if (refNode != null && !refNode.isNull()) {
            if (!refNode.isString() || !SAFE_CLIENT_REF.matcher(refNode.asString()).matches()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "client_reference must be 1 to 64 characters matching [A-Za-z0-9_.:-]");
            }
            clientReference = refNode.asString();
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

        return new CheckoutSessionService.CreateSessionInput(
                amountPaise, currency, successUrl, cancelUrl, clientReference, feePayer);
    }

    private static String validateOptionalUrlField(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    fieldName + " must be a string");
        }
        return CheckoutUrlValidator.validateOptionalUrl(node.asString(), fieldName);
    }

    private static String validateOptionalIdempotencyKey(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        String trimmed = headerValue.trim();
        RealCardDataGuard.assertNoCardDataForIdempotencyKey(trimmed);
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters matching [A-Za-z0-9_.:-]");
        }
        return trimmed;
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
}
