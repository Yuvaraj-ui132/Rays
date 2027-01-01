package com.rays.payments.auth;

import com.rays.payments.common.ApiError;
import com.rays.payments.common.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Optional;

/**
 * Authenticates {@code Authorization: Bearer rk_test_...} (API keys) or {@code rs_test_...}
 * (merchant session tokens) on {@code /v1/**} endpoints (excluding {@code /v1/admin/**} and
 * public {@code POST /v1/auth/signup} / {@code POST /v1/auth/login}).
 * Returns identical 401 responses for missing, malformed, unknown, expired, or revoked credentials.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class MerchantApiKeyFilter extends OncePerRequestFilter {

    public static final String MERCHANT_ID_ATTR = "rayspay.merchantId";
    public static final String API_KEY_PREFIX_ATTR = "rayspay.apiKeyPrefix";
    public static final String AUTH_TYPE_ATTR = "rayspay.authType";
    public static final String SESSION_ID_ATTR = "rayspay.sessionId";
    public static final String SESSION_EXPIRES_AT_ATTR = "rayspay.sessionExpiresAt";
    private static final String BEARER_PREFIX = "Bearer ";

    private final MerchantAuthService merchantAuthService;
    private final MerchantSessionService merchantSessionService;
    private final ObjectMapper objectMapper;

    public MerchantApiKeyFilter(
            MerchantAuthService merchantAuthService,
            MerchantSessionService merchantSessionService,
            ObjectMapper objectMapper) {
        this.merchantAuthService = merchantAuthService;
        this.merchantSessionService = merchantSessionService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path.equals("/v1/admin") || path.startsWith("/v1/admin/")) {
            return true;
        }
        if ("POST".equalsIgnoreCase(request.getMethod())
                && (path.equals("/v1/auth/signup") || path.equals("/v1/auth/login"))) {
            return true;
        }
        return !(path.equals("/v1") || path.startsWith("/v1/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        String presentedToken = null;
        if (authHeader != null && authHeader.startsWith(BEARER_PREFIX)) {
            presentedToken = authHeader.substring(BEARER_PREFIX.length()).trim();
        }

        if (presentedToken != null && presentedToken.startsWith(SessionTokenGenerator.TOKEN_TYPE_PREFIX)) {
            Optional<MerchantSessionService.AuthenticatedSession> session =
                    merchantSessionService.authenticate(presentedToken);
            if (session.isEmpty()) {
                writeUnauthorized(request, response);
                return;
            }
            request.setAttribute(MERCHANT_ID_ATTR, session.get().merchantId());
            request.setAttribute(API_KEY_PREFIX_ATTR, session.get().tokenPrefix());
            request.setAttribute(AUTH_TYPE_ATTR, "session");
            request.setAttribute(SESSION_ID_ATTR, session.get().sessionId());
            request.setAttribute(SESSION_EXPIRES_AT_ATTR, session.get().expiresAt());
            filterChain.doFilter(request, response);
            return;
        }

        Optional<MerchantAuthService.AuthenticatedMerchant> authenticated = presentedToken != null
                ? merchantAuthService.authenticateWithPrefix(presentedToken)
                : Optional.empty();

        if (authenticated.isEmpty()) {
            writeUnauthorized(request, response);
            return;
        }

        request.setAttribute(MERCHANT_ID_ATTR, authenticated.get().merchantId());
        request.setAttribute(API_KEY_PREFIX_ATTR, authenticated.get().keyPrefix());
        request.setAttribute(AUTH_TYPE_ATTR, "api_key");
        filterChain.doFilter(request, response);
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String requestId = RequestIdFilter.resolveRequestId(request);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(
                new ApiError("UNAUTHORIZED", "Invalid or missing credentials", requestId)));
    }
}
