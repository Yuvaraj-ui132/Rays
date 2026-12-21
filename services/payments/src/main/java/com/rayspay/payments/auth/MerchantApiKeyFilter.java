package com.rayspay.payments.auth;

import com.rayspay.payments.common.ApiError;
import com.rayspay.payments.common.RequestIdFilter;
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
 * Authenticates {@code Authorization: Bearer rk_test_...} on {@code /v1/**} endpoints.
 * Returns identical 401 responses for missing, malformed, unknown, or revoked keys.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class MerchantApiKeyFilter extends OncePerRequestFilter {

    public static final String MERCHANT_ID_ATTR = "rayspay.merchantId";
    public static final String API_KEY_PREFIX_ATTR = "rayspay.apiKeyPrefix";
    private static final String BEARER_PREFIX = "Bearer ";

    private final MerchantAuthService merchantAuthService;
    private final ObjectMapper objectMapper;

    public MerchantApiKeyFilter(MerchantAuthService merchantAuthService, ObjectMapper objectMapper) {
        this.merchantAuthService = merchantAuthService;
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
        return !(path.equals("/v1") || path.startsWith("/v1/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        String presentedKey = null;
        if (authHeader != null && authHeader.startsWith(BEARER_PREFIX)) {
            presentedKey = authHeader.substring(BEARER_PREFIX.length()).trim();
        }

        Optional<MerchantAuthService.AuthenticatedMerchant> authenticated = presentedKey != null
                ? merchantAuthService.authenticateWithPrefix(presentedKey)
                : Optional.empty();

        if (authenticated.isEmpty()) {
            writeUnauthorized(request, response);
            return;
        }

        request.setAttribute(MERCHANT_ID_ATTR, authenticated.get().merchantId());
        request.setAttribute(API_KEY_PREFIX_ATTR, authenticated.get().keyPrefix());
        filterChain.doFilter(request, response);
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String requestId = RequestIdFilter.resolveRequestId(request);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(
                new ApiError("UNAUTHORIZED", "Invalid or missing API key", requestId)));
    }
}
