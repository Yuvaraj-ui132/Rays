package com.rayspay.payments.auth;

import com.rayspay.payments.common.InMemoryRateLimiter;
import com.rayspay.payments.common.IpRateLimitFilter;
import com.rayspay.payments.common.PaymentsProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * Single-instance per-API-key rate limiter executed AFTER merchant API key authentication on {@code /v1/**}.
 * Keys on the non-secret {@code key_prefix} stored on the request by {@link MerchantApiKeyFilter}.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 15)
public class ApiKeyRateLimitFilter extends OncePerRequestFilter {

    private final InMemoryRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;

    public ApiKeyRateLimitFilter(PaymentsProperties properties, ObjectMapper objectMapper) {
        this.rateLimiter = new InMemoryRateLimiter(
                properties.getRateLimit().getKeyPerMinute(),
                properties.getRateLimit().getMaxBuckets()
        );
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return !(path.equals("/v1") || path.startsWith("/v1/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        Object keyPrefixAttr = request.getAttribute(MerchantApiKeyFilter.API_KEY_PREFIX_ATTR);
        if (keyPrefixAttr instanceof String keyPrefix && !keyPrefix.isBlank()) {
            InMemoryRateLimiter.Decision decision = rateLimiter.tryAcquire(keyPrefix);
            if (!decision.allowed()) {
                IpRateLimitFilter.writeRateLimited(request, response, decision.retryAfterSeconds(), objectMapper);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
