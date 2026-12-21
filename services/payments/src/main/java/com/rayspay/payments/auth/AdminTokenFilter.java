package com.rayspay.payments.auth;

import com.rayspay.payments.common.ApiError;
import com.rayspay.payments.common.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * Protects {@code /internal/**} endpoints using {@code X-Admin-Token} compared in constant time.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AdminTokenFilter extends OncePerRequestFilter {

    public static final String ADMIN_TOKEN_HEADER = "X-Admin-Token";

    private final AdminTokenValidator adminTokenValidator;
    private final ObjectMapper objectMapper;

    public AdminTokenFilter(AdminTokenValidator adminTokenValidator, ObjectMapper objectMapper) {
        this.adminTokenValidator = adminTokenValidator;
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
            String requestId = RequestIdFilter.resolveRequestId(request);
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(objectMapper.writeValueAsString(
                    new ApiError("UNAUTHORIZED", "Invalid or missing admin token", requestId)));
            return;
        }
        filterChain.doFilter(request, response);
    }
}
