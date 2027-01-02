package com.rays.payments.checkout;

import com.rays.payments.auth.MerchantApiKeyFilter;
import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.common.RealCardDataGuard;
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
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/v1/payment-links")
public class PaymentLinkController {

    private static final Set<String> ALLOWED_FIELDS = Set.of(
            "amount", "currency", "description", "fee_payer", "expires_at");
    private static final Set<String> ALLOWED_FEE_PAYERS = Set.of("merchant", "customer");
    private static final int MAX_DESCRIPTION_LEN = 255;

    private final PaymentLinkService linkService;
    private final long minAmountPaise;
    private final long maxAmountPaise;
    private final int maxBodyBytes;
    private final JsonMapper strictMapper;

    public PaymentLinkController(PaymentLinkService linkService, PaymentsProperties properties) {
        this.linkService = linkService;
        this.minAmountPaise = Math.max(1L, properties.getCheckout().getMinAmountPaise());
        this.maxAmountPaise = properties.getMaxAmountPaise();
        this.maxBodyBytes = properties.getMaxBodyBytes();
        this.strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PaymentLinkService.PaymentLinkResponse> createLink(HttpServletRequest request)
            throws IOException {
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

        JsonNode root = parseStrictJsonObject(rawBody);
        RealCardDataGuard.assertNoCardData(root);

        PaymentLinkService.CreateLinkInput input = validateCreatePayload(root);
        PaymentLinkService.PaymentLinkResponse created = linkService.createLink(merchantId, input);
        return ResponseEntity.status(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(created);
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, List<PaymentLinkService.PaymentLinkResponse>> listLinks(
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        if (limit < 1 || limit > 100) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit must be between 1 and 100");
        }
        return Map.of("data", linkService.listLinks(merchantId, limit));
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public PaymentLinkService.PaymentLinkResponse getLink(
            @PathVariable UUID id,
            HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        return linkService.getLink(merchantId, id);
    }

    @PostMapping(value = "/{id}/deactivate", produces = MediaType.APPLICATION_JSON_VALUE)
    public PaymentLinkService.PaymentLinkResponse deactivateLink(
            @PathVariable UUID id,
            HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        return linkService.deactivateLink(merchantId, id);
    }

    private PaymentLinkService.CreateLinkInput validateCreatePayload(JsonNode root) {
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!ALLOWED_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }

        JsonNode amountNode = root.get("amount");
        if (amountNode == null || amountNode.isNull()
                || !amountNode.isIntegralNumber() || !amountNode.canConvertToLong()) {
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
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "currency must be INR");
            }
            currency = currencyNode.asString();
        }

        JsonNode descNode = root.get("description");
        if (descNode == null || descNode.isNull() || !descNode.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "description must be a non-empty string");
        }
        String description = descNode.asString().trim();
        if (description.isEmpty() || description.length() > MAX_DESCRIPTION_LEN) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "description must be 1 to " + MAX_DESCRIPTION_LEN + " characters");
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

        Instant expiresAt = null;
        JsonNode expNode = root.get("expires_at");
        if (expNode != null && !expNode.isNull()) {
            if (!expNode.isString() || expNode.asString().isBlank()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "expires_at must be an ISO-8601 timestamp string");
            }
            try {
                expiresAt = Instant.parse(expNode.asString().trim());
            } catch (DateTimeParseException ex) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "expires_at must be a valid ISO-8601 timestamp");
            }
        }

        return new PaymentLinkService.CreateLinkInput(amountPaise, currency, description, feePayer, expiresAt);
    }

    private UUID requireMerchantId(HttpServletRequest request) {
        Object attr = request.getAttribute(MerchantApiKeyFilter.MERCHANT_ID_ATTR);
        if (attr instanceof UUID merchantId) {
            return merchantId;
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing credentials");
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
