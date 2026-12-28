package com.rays.payments.webhook;

import com.rays.payments.api.PaymentController;
import com.rays.payments.auth.MerchantApiKeyFilter;
import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.common.RealCardDataGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/v1/webhook-endpoints")
public class WebhookEndpointController {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.:-]{1,128}$");
    private static final Set<String> ALLOWED_FIELDS = Set.of("url");

    private final WebhookEndpointService service;
    private final boolean allowInsecure;
    private final int maxBodyBytes;
    private final JsonMapper strictMapper;

    public WebhookEndpointController(WebhookEndpointService service, PaymentsProperties properties) {
        this.service = service;
        this.allowInsecure = properties.getWebhooks().isAllowInsecure();
        this.maxBodyBytes = properties.getMaxBodyBytes();
        this.strictMapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> registerEndpoint(HttpServletRequest request) throws IOException {
        UUID merchantId = requireMerchantId(request);
        requireJsonContentType(request);
        String idempotencyKey = validateIdempotencyKey(request.getHeader(PaymentController.IDEMPOTENCY_KEY_HEADER));

        byte[] rawBody = request.getInputStream().readNBytes(maxBodyBytes + 1);
        if (rawBody.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds " + maxBodyBytes + " bytes limit");
        }
        if (rawBody.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Request body must be valid JSON");
        }

        JsonNode root;
        try {
            root = strictMapper.readTree(rawBody);
        } catch (JacksonException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Malformed JSON request body");
        }
        if (root == null || !root.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body must be a JSON object");
        }
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!ALLOWED_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Unknown field in request body");
            }
        }
        JsonNode urlNode = root.get("url");
        if (urlNode == null || !urlNode.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url must be a string");
        }
        String validatedUrl = WebhookUrlValidator.validate(urlNode.asString(), allowInsecure);

        WebhookEndpointService.RegistrationResult result =
                service.registerEndpoint(merchantId, idempotencyKey, validatedUrl);

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status())
                .contentType(MediaType.APPLICATION_JSON);
        if (result.replayed()) {
            builder.header(PaymentController.IDEMPOTENT_REPLAYED_HEADER, "true");
        }
        return builder.body(result.bodyJson());
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, List<WebhookEndpointService.WebhookEndpointResponse>> listEndpoints(HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        return Map.of("data", service.listEndpoints(merchantId));
    }

    @PostMapping(value = "/{id}/rotate-secret", produces = MediaType.APPLICATION_JSON_VALUE)
    public WebhookEndpointService.RotateSecretResponse rotateSecret(
            @PathVariable UUID id,
            HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        return service.rotateSecret(merchantId, id);
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> deleteEndpoint(@PathVariable UUID id, HttpServletRequest request) {
        UUID merchantId = requireMerchantId(request);
        service.deleteEndpoint(merchantId, id);
        return Map.of("deleted", true, "id", id.toString());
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
}
