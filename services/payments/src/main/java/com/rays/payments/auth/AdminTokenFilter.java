package com.rays.payments.auth;

import com.rays.payments.common.ApiError;
import com.rays.payments.common.ClientIpResolver;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.common.RequestIdFilter;
import com.rays.payments.merchant.AdminAuditLogService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * Protects {@code /internal/**} (excluding HMAC-signed processor and checkout callbacks)
 * and {@code /v1/admin/**} endpoints using {@code X-Admin-Token} compared in constant time.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AdminTokenFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminTokenFilter.class);
    public static final String ADMIN_TOKEN_HEADER = "X-Admin-Token";

    private final AdminTokenValidator adminTokenValidator;
    private final AdminAuditLogService auditLogService;
    private final PaymentsProperties properties;
    private final ObjectMapper objectMapper;

    public AdminTokenFilter(
            AdminTokenValidator adminTokenValidator,
            AdminAuditLogService auditLogService,
            PaymentsProperties properties,
            ObjectMapper objectMapper) {
        this.adminTokenValidator = adminTokenValidator;
        this.auditLogService = auditLogService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path.equals("/internal/processor-events") || path.startsWith("/internal/processor-events/")
                || path.equals("/internal/checkout") || path.startsWith("/internal/checkout/")) {
            return true;
        }
        return !(path.equals("/internal") || path.startsWith("/internal/")
                || path.equals("/v1/admin") || path.startsWith("/v1/admin/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String presentedToken = request.getHeader(ADMIN_TOKEN_HEADER);
        if (!adminTokenValidator.isValid(presentedToken)) {
            recordAuthFailure(request);
            String requestId = RequestIdFilter.resolveRequestId(request);
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(objectMapper.writeValueAsString(
                    new ApiError("UNAUTHORIZED", "Invalid or missing admin token", requestId)));
            return;
        }
        filterChain.doFilter(request, response);
    }

    private void recordAuthFailure(HttpServletRequest request) {
        try {
            String clientIp = ClientIpResolver.resolve(request, properties.getTrustProxyHops());
            String method = request.getMethod() == null ? "UNKNOWN" : request.getMethod();
            auditLogService.recordAdminAuthFailure(clientIp, method);
        } catch (RuntimeException ex) {
            log.warn("Failed to record admin auth failure audit count=1 type={}", ex.getClass().getSimpleName());
        }
    }
}
