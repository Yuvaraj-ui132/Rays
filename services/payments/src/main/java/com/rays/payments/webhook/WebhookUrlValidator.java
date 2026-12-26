package com.rays.payments.webhook;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.RealCardDataGuard;
import org.springframework.http.HttpStatus;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Validates merchant webhook destination URLs before persistence and Hookmend registration.
 *
 * <p>When {@code allowInsecure} is {@code false}, rejects {@code http:}, userinfo, fragments,
 * reserved local hostnames ({@code localhost}, {@code *.localhost}, {@code *.internal}, {@code *.local}),
 * private/loopback/link-local/metadata/CGNAT/multicast/reserved IPv4 literals (including decimal,
 * octal, hex, and shorthand encodings), and non-global IPv6 literals (including IPv4-mapped forms).
 *
 * <p><strong>Note:</strong> Hostnames are NOT DNS-resolved here to avoid TOCTOU/blocking lookups during
 * registration; DNS pinning and SSRF resolution enforcement happen in Hookmend at delivery time.
 */
public final class WebhookUrlValidator {

    public static final int MAX_URL_LENGTH = 2048;

    private WebhookUrlValidator() {
    }

    public static String validate(String rawUrl, boolean allowInsecure) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url is required");
        }
        String trimmed = rawUrl.trim();
        RealCardDataGuard.assertNoCardData(trimmed);

        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must not exceed " + MAX_URL_LENGTH + " characters");
        }

        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url is malformed");
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", "url must include a scheme");
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"https".equals(lowerScheme) && !(allowInsecure && "http".equals(lowerScheme))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    allowInsecure ? "url must use http or https scheme" : "url must use https scheme");
        }

        if (uri.getRawUserInfo() != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must not contain embedded credentials");
        }
        if (uri.getRawFragment() != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must not contain a fragment");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url must include a valid host");
        }

        if (!allowInsecure) {
            rejectDisallowedHost(host);
        }

        return trimmed;
    }

    private static void rejectDisallowedHost(String rawHost) {
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            String inner = host.substring(1, host.length() - 1);
            int zoneIdx = inner.indexOf('%');
            if (zoneIdx >= 0) {
                inner = inner.substring(0, zoneIdx);
            }
            rejectDisallowedIpv6(inner);
            return;
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()
                || host.equals("localhost")
                || host.endsWith(".localhost")
                || host.endsWith(".internal")
                || host.endsWith(".local")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url host is not allowed");
        }
        Long ipv4 = parseIpv4Flexible(host);
        if (ipv4 != null && isDisallowedIpv4(ipv4)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url host must be a public address");
        }
    }

    private static void rejectDisallowedIpv6(String inner) {
        byte[] bytes;
        try {
            // InetAddress.getByName on a raw IPv6 literal does not perform DNS lookup.
            bytes = InetAddress.getByName(inner).getAddress();
        } catch (UnknownHostException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url host is not allowed");
        }
        if (bytes.length == 4) {
            long ipv4 = ((bytes[0] & 0xFFL) << 24)
                    | ((bytes[1] & 0xFFL) << 16)
                    | ((bytes[2] & 0xFFL) << 8)
                    | (bytes[3] & 0xFFL);
            if (isDisallowedIpv4(ipv4)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                        "url host must be a public address");
            }
            return;
        }
        if (bytes.length != 16) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url host is not allowed");
        }
        boolean allZeroPrefix15 = true;
        for (int i = 0; i < 15; i++) {
            if (bytes[i] != 0) {
                allZeroPrefix15 = false;
                break;
            }
        }
        // :: (unspecified) or ::1 (loopback)
        if (allZeroPrefix15 && (bytes[15] == 0 || bytes[15] == 1)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url host must be a public address");
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        // fc00::/7 (ULA), fe80::/10 (link-local), ff00::/8 (multicast)
        if ((b0 & 0xFE) == 0xFC || (b0 == 0xFE && (b1 & 0xC0) == 0x80) || b0 == 0xFF) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                    "url host must be a public address");
        }
        // IPv4-mapped (::ffff:0:0/96) or IPv4-compatible (::/96)
        boolean zeroPrefix10 = true;
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                zeroPrefix10 = false;
                break;
            }
        }
        boolean isIpv4Mapped = zeroPrefix10 && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF;
        boolean isIpv4Compat = zeroPrefix10 && bytes[10] == 0 && bytes[11] == 0;
        if (isIpv4Mapped || isIpv4Compat) {
            long embedded = ((bytes[12] & 0xFFL) << 24)
                    | ((bytes[13] & 0xFFL) << 16)
                    | ((bytes[14] & 0xFFL) << 8)
                    | (bytes[15] & 0xFFL);
            if (isDisallowedIpv4(embedded)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL",
                        "url host must be a public address");
            }
        }
    }

    /**
     * Parses IPv4 literals including decimal (2130706433), octal (0177.0.0.1), hex (0x7f.1),
     * and shorthand 1/2/3-part POSIX forms. Returns {@code null} for regular DNS hostnames.
     */
    private static Long parseIpv4Flexible(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return null;
        }
        long[] vals = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            Long parsed = parseIpv4Part(parts[i]);
            if (parsed == null) {
                return null;
            }
            vals[i] = parsed;
        }
        int n = vals.length;
        for (int i = 0; i < n - 1; i++) {
            if (vals[i] > 255L) {
                return null;
            }
        }
        long lastMax = (1L << (8 * (5 - n))) - 1L;
        if (vals[n - 1] > lastMax) {
            return null;
        }
        long result = vals[n - 1];
        for (int i = 0; i < n - 1; i++) {
            result |= vals[i] << (8 * (3 - i));
        }
        return result & 0xFFFFFFFFL;
    }

    private static Long parseIpv4Part(String part) {
        if (part.isEmpty()) {
            return null;
        }
        try {
            if (part.startsWith("0x")) {
                if (part.length() <= 2) return null;
                long v = Long.parseLong(part.substring(2), 16);
                return v >= 0 ? v : null;
            }
            if (part.length() > 1 && part.startsWith("0")) {
                for (int i = 0; i < part.length(); i++) {
                    char c = part.charAt(i);
                    if (c < '0' || c > '7') return null;
                }
                return Long.parseLong(part, 8);
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') return null;
            }
            return Long.parseLong(part, 10);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean isDisallowedIpv4(long ip) {
        long a = (ip >>> 24) & 0xFFL;
        long b = (ip >>> 16) & 0xFFL;
        if (a == 0 || a == 10 || a == 127) return true;
        if (a == 169 && b == 254) return true; // link-local & cloud metadata
        if (a == 172 && b >= 16 && b <= 31) return true; // RFC1918
        if (a == 192 && b == 168) return true; // RFC1918
        if (a == 100 && b >= 64 && b <= 127) return true; // CGNAT
        return a >= 224; // multicast & reserved
    }
}
