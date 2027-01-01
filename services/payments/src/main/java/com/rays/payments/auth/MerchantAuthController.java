package com.rays.payments.auth;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.ClientIpResolver;
import com.rays.payments.common.InMemoryRateLimiter;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.common.RealCardDataGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Merchant signup, login, logout, and current-merchant endpoints under {@code /v1/auth}.
 * Public signup is off by default ({@code PAYMENTS_AUTH_SIGNUP_ENABLED=false}).
 * Brute-force rate limits apply per client IP (signup &amp; login) and per normalized email (login).
 */
@RestController
@RequestMapping("/v1/auth")
public class MerchantAuthController {

    private static final Set<String> SIGNUP_FIELDS = Set.of("businessName", "email", "password");
    private static final Set<String> LOGIN_FIELDS = Set.of("email", "password");
    private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final int MAX_LOGIN_PASSWORD_CHARS = 128;

    private final MerchantSessionService sessionService;
    private final InMemoryRateLimiter signupIpLimiter;
    private final InMemoryRateLimiter loginIpLimiter;
    private final InMemoryRateLimiter loginEmailLimiter;
    private final int trustProxyHops;

    public MerchantAuthController(MerchantSessionService sessionService, PaymentsProperties properties) {
        this.sessionService = sessionService;
        int maxBuckets = properties.getRateLimit().getMaxBuckets();
        this.signupIpLimiter = new InMemoryRateLimiter(properties.getAuth().getSignupIpPerMinute(), maxBuckets);
        this.loginIpLimiter = new InMemoryRateLimiter(properties.getAuth().getLoginIpPerMinute(), maxBuckets);
        this.loginEmailLimiter = new InMemoryRateLimiter(properties.getAuth().getLoginEmailPerMinute(), maxBuckets);
        this.trustProxyHops = properties.getTrustProxyHops();
    }

    @PostMapping(value = "/signup", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<MerchantSessionService.AuthSessionResponse> signup(
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        if (!sessionService.isSignupEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SIGNUP_DISABLED", "Public merchant signup is disabled");
        }

        String clientIp = ClientIpResolver.resolve(request, trustProxyHops);
        enforceRateLimit(signupIpLimiter, clientIp);

        validateAllowedFields(body, SIGNUP_FIELDS);
        String businessName = requireString(body, "businessName", 1, 255);
        String email = requireString(body, "email", 3, 255);
        String password = requireStringNoTrim(body, "password", 1, MAX_LOGIN_PASSWORD_CHARS);

        RealCardDataGuard.assertNoCardData(businessName);
        RealCardDataGuard.assertNoCardData(email);

        if (!SIMPLE_EMAIL.matcher(email.trim()).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "email must be a valid email address");
        }

        MerchantSessionService.AuthSessionResponse response = sessionService.signup(businessName, email, password);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public MerchantSessionService.AuthSessionResponse login(
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        String clientIp = ClientIpResolver.resolve(request, trustProxyHops);
        enforceRateLimit(loginIpLimiter, clientIp);

        validateAllowedFields(body, LOGIN_FIELDS);
        String email = requireString(body, "email", 1, 255);
        String password = requireStringNoTrim(body, "password", 1, MAX_LOGIN_PASSWORD_CHARS);

        String emailNorm = MerchantSessionService.normalizeEmail(email);
        enforceRateLimit(loginEmailLimiter, emailNorm);

        return sessionService.login(email, password);
    }

    @PostMapping(value = "/logout", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Boolean> logout(HttpServletRequest request) {
        Object authType = request.getAttribute(MerchantApiKeyFilter.AUTH_TYPE_ATTR);
        Object sessionIdAttr = request.getAttribute(MerchantApiKeyFilter.SESSION_ID_ATTR);
        if (!"session".equals(authType) || !(sessionIdAttr instanceof UUID sessionId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing session token");
        }
        sessionService.logout(sessionId);
        return Map.of("revoked", true);
    }

    @GetMapping(value = "/me", produces = MediaType.APPLICATION_JSON_VALUE)
    public MerchantSessionService.CurrentMerchantResponse me(HttpServletRequest request) {
        Object merchantIdAttr = request.getAttribute(MerchantApiKeyFilter.MERCHANT_ID_ATTR);
        if (!(merchantIdAttr instanceof UUID merchantId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing credentials");
        }
        Object authTypeAttr = request.getAttribute(MerchantApiKeyFilter.AUTH_TYPE_ATTR);
        String authType = authTypeAttr instanceof String s ? s : "api_key";
        Object expiresAttr = request.getAttribute(MerchantApiKeyFilter.SESSION_EXPIRES_AT_ATTR);
        Instant expiresAt = expiresAttr instanceof Instant i ? i : null;
        return sessionService.getCurrentMerchant(merchantId, authType, expiresAt);
    }

    private static void enforceRateLimit(InMemoryRateLimiter limiter, String key) {
        InMemoryRateLimiter.Decision decision = limiter.tryAcquire(key);
        if (!decision.allowed()) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    "Too many requests; please retry later",
                    decision.retryAfterSeconds()
            );
        }
    }

    private static void validateAllowedFields(JsonNode body, Set<String> allowed) {
        if (body == null || !body.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body must be a JSON object");
        }
        for (var entry : body.properties()) {
            if (!allowed.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Unknown field in request body");
            }
        }
    }

    private static String requireString(JsonNode body, String field, int minLen, int maxLen) {
        JsonNode node = body.get(field);
        if (node == null || !node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " is required");
        }
        String value = node.asString().trim();
        if (value.length() < minLen || value.length() > maxLen) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    field + " must be " + minLen + " to " + maxLen + " characters"
            );
        }
        return value;
    }

    private static String requireStringNoTrim(JsonNode body, String field, int minLen, int maxLen) {
        JsonNode node = body.get(field);
        if (node == null || !node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " is required");
        }
        String value = node.asString();
        if (value.length() < minLen || value.length() > maxLen) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    field + " must be " + minLen + " to " + maxLen + " characters"
            );
        }
        return value;
    }
}
