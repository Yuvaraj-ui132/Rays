package com.rayspay.payments.common;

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

/**
 * Single-instance per-IP rate limiter executed BEFORE authentication on {@code /v1/**}
 * and admin bootstrap {@code /internal/merchants/**}.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class IpRateLimitFilter extends OncePerRequestFilter {

    private final InMemoryRateLimiter rateLimiter;
    private final int trustProxyHops;
    private final ObjectMapper objectMapper;

    public IpRateLimitFilter(PaymentsProperties properties, ObjectMapper objectMapper) {
        this.rateLimiter = new InMemoryRateLimiter(
                properties.getRateLimit().getIpPerMinute(),
                properties.getRateLimit().getMaxBuckets()
        );
        this.trustProxyHops = properties.getTrustProxyHops();
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return !(path.equals("/v1") || path.startsWith("/v1/")
                || path.equals("/internal/merchants") || path.startsWith("/internal/merchants/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String clientIp = ClientIpResolver.resolve(request, trustProxyHops);
        InMemoryRateLimiter.Decision decision = rateLimiter.tryAcquire(clientIp);
        if (!decision.allowed()) {
            writeRateLimited(request, response, decision.retryAfterSeconds(), objectMapper);
            return;
        }
        filterChain.doFilter(request, response);
    }

    public static void writeRateLimited(
            HttpServletRequest request,
            HttpServletResponse response,
            int retryAfterSeconds,
            ObjectMapper objectMapper) throws IOException {
        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, retryAfterSeconds)));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(
                new ApiError(
                        "RATE_LIMIT_EXCEEDED",
                        "Too many requests; please retry later",
                        RequestIdFilter.resolveRequestId(request)
                )
        ));
    }
}
