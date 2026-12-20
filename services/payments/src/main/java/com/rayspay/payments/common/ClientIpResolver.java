package com.rayspay.payments.common;

import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Resolves the client IP from socket address unless {@code trustProxyHops > 0},
 * in which case it selects the Nth entry from the right of {@code X-Forwarded-For}.
 */
public final class ClientIpResolver {

    private static final String X_FORWARDED_FOR = "X-Forwarded-For";

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request, int trustProxyHops) {
        String remoteAddr = request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
        if (trustProxyHops <= 0) {
            return remoteAddr;
        }

        List<String> hops = new ArrayList<>();
        Enumeration<String> headers = request.getHeaders(X_FORWARDED_FOR);
        if (headers != null) {
            while (headers.hasMoreElements()) {
                String value = headers.nextElement();
                if (value == null || value.isBlank()) {
                    continue;
                }
                for (String part : value.split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) {
                        hops.add(trimmed);
                    }
                }
            }
        }

        if (hops.size() < trustProxyHops) {
            return remoteAddr;
        }
        return hops.get(hops.size() - trustProxyHops);
    }
}
