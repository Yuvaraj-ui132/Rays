package com.rayspay.payments.ledger;

import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * REST client for LedgerGuard v1.0.1 using Java 21 {@link HttpClient}.
 * Uses short-lived least-privilege HS256 JWTs, strict timeouts, and no automatic retries.
 * Never logs secrets, tokens, or ledger response bodies.
 */
@Component
public class LedgerClient {

    private static final Logger log = LoggerFactory.getLogger(LedgerClient.class);

    private static final List<String> ROLE_INGESTION = List.of("INGESTION");
    private static final List<String> ROLE_OPS_MAKER = List.of("OPS_MAKER");
    private static final List<String> ROLE_SANDBOX_APPROVER = List.of("OPS_CHECKER", "SENIOR_CHECKER");
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 100;

    private final String baseUrl;
    private final Duration readTimeout;
    private final HttpClient httpClient;
    private final LedgerJwtSigner jwtSigner;
    private final ObjectMapper objectMapper;

    public LedgerClient(
            PaymentsProperties properties,
            LedgerJwtSigner jwtSigner,
            ObjectMapper objectMapper) {
        String rawBase = properties.getLedger().getBaseUrl();
        this.baseUrl = (rawBase == null ? "http://127.0.0.1:8081" : rawBase.trim()).replaceAll("/+$", "");
        Duration connectTimeout = Duration.ofMillis(Math.max(100, properties.getLedger().getConnectTimeoutMs()));
        this.readTimeout = Duration.ofMillis(Math.max(100, properties.getLedger().getReadTimeoutMs()));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
        this.jwtSigner = jwtSigner;
        this.objectMapper = objectMapper;
    }

    public LedgerAccount createAccount(String code, String name, String accountType, String currency) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("name", name);
        body.put("accountType", accountType);
        body.put("currency", currency);

        String token = jwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, ROLE_OPS_MAKER);
        HttpResponse<String> response = send("POST", "/api/v1/accounts", token, null, objectMapper.writeValueAsString(body));
        if (response.statusCode() == 201) {
            return parseAccount(parseJson(response.body()));
        }
        if (response.statusCode() == 409) {
            throw new LedgerConflictException();
        }
        throw mapError(response);
    }

    public Optional<LedgerAccount> findAccountByCode(String code) {
        String token = jwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, ROLE_OPS_MAKER);
        for (int page = 0; page < MAX_PAGES; page++) {
            HttpResponse<String> response = send(
                    "GET", "/api/v1/accounts?page=" + page + "&size=" + PAGE_SIZE, token, null, null);
            if (response.statusCode() != 200) {
                throw mapError(response);
            }
            JsonNode root = parseJson(response.body());
            JsonNode content = root.get("content");
            if (content == null || !content.isArray() || content.isEmpty()) {
                return Optional.empty();
            }
            for (JsonNode item : content) {
                if (code.equals(item.get("code").asString())) {
                    return Optional.of(parseAccount(item));
                }
            }
            if (root.has("last") && root.get("last").asBoolean()) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    public LedgerAccount getAccount(UUID accountId) {
        String token = jwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, ROLE_OPS_MAKER);
        HttpResponse<String> response = send("GET", "/api/v1/accounts/" + accountId, token, null, null);
        if (response.statusCode() == 200) {
            return parseAccount(parseJson(response.body()));
        }
        throw mapError(response);
    }

    /**
     * Posts a single balanced PAYMENT journal (2 legs when fee == 0, 3 legs when fee > 0).
     */
    public UUID postCaptureJournal(
            UUID paymentId,
            UUID clearingAccountId,
            UUID merchantAccountId,
            UUID feesAccountId,
            long amountPaise,
            long feePaise) {
        String key = "capture:" + paymentId;
        long netPaise = amountPaise - feePaise;

        List<Map<String, Object>> postings = new ArrayList<>(3);
        postings.add(posting(clearingAccountId, "DEBIT", amountPaise));
        postings.add(posting(merchantAccountId, "CREDIT", netPaise));
        if (feePaise > 0) {
            postings.add(posting(feesAccountId, "CREDIT", feePaise));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("referenceId", key);
        body.put("description", "Rayspay capture " + paymentId);
        body.put("entryType", "PAYMENT");
        body.put("currency", "INR");
        body.put("postings", postings);

        String token = jwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, ROLE_INGESTION);
        HttpResponse<String> response = send("POST", "/api/v1/journals", token, key, objectMapper.writeValueAsString(body));
        if (response.statusCode() == 201) {
            JsonNode json = parseJson(response.body());
            return UUID.fromString(json.get("journalEntryId").asString());
        }
        throw mapError(response);
    }

    /**
     * Executes LedgerGuard's two-step reversal workflow safely and idempotently.
     * Step 1 uses {@code rayspay-payments} (OPS_MAKER); Step 2 uses {@code rayspay-sandbox-approver}
     * (OPS_CHECKER + SENIOR_CHECKER) as a sandbox simplification.
     */
    public UUID reverseJournal(UUID paymentId, UUID captureJournalId) {
        String reason = "refund:" + paymentId;
        String approvalIdempotencyKey = "refund:" + paymentId;

        UUID requestId = null;
        String makerToken = jwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, ROLE_OPS_MAKER);
        String reqBody = objectMapper.writeValueAsString(Map.of("reason", reason));
        HttpResponse<String> reqResp = send(
                "POST", "/api/v1/journals/" + captureJournalId + "/reversal-requests", makerToken, null, reqBody);

        if (reqResp.statusCode() == 201) {
            requestId = UUID.fromString(parseJson(reqResp.body()).get("id").asString());
        } else if (reqResp.statusCode() == 409) {
            Optional<UUID> pendingId = findReversalRequestByJournal(captureJournalId, "PENDING", false);
            if (pendingId.isPresent()) {
                requestId = pendingId.get();
            } else {
                Optional<UUID> approvedJournalId = findReversalRequestByJournal(captureJournalId, "APPROVED", true);
                if (approvedJournalId.isPresent()) {
                    return approvedJournalId.get();
                }
                throw mapError(reqResp);
            }
        } else {
            throw mapError(reqResp);
        }

        String approverToken = jwtSigner.mintToken(LedgerJwtSigner.SANDBOX_APPROVER_IDENTITY, ROLE_SANDBOX_APPROVER);
        HttpResponse<String> approveResp = send(
                "POST",
                "/api/v1/reversal-requests/" + requestId + "/approve",
                approverToken,
                approvalIdempotencyKey,
                null
        );

        if (approveResp.statusCode() == 201) {
            return UUID.fromString(parseJson(approveResp.body()).get("journalEntryId").asString());
        }
        if (approveResp.statusCode() == 409) {
            Optional<UUID> approvedJournalId = findReversalRequestByJournal(captureJournalId, "APPROVED", true);
            if (approvedJournalId.isPresent()) {
                return approvedJournalId.get();
            }
        }
        throw mapError(approveResp);
    }

    private Optional<UUID> findReversalRequestByJournal(
            UUID captureJournalId,
            String status,
            boolean returnReversalJournalId) {
        String token = jwtSigner.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, ROLE_OPS_MAKER);
        for (int page = 0; page < MAX_PAGES; page++) {
            HttpResponse<String> response = send(
                    "GET",
                    "/api/v1/reversal-requests?status=" + status + "&page=" + page + "&size=" + PAGE_SIZE,
                    token,
                    null,
                    null
            );
            if (response.statusCode() != 200) {
                throw mapError(response);
            }
            JsonNode root = parseJson(response.body());
            JsonNode content = root.get("content");
            if (content == null || !content.isArray() || content.isEmpty()) {
                return Optional.empty();
            }
            for (JsonNode item : content) {
                JsonNode jeId = item.get("journalEntryId");
                if (jeId != null && captureJournalId.toString().equals(jeId.asString())) {
                    if (returnReversalJournalId) {
                        JsonNode revId = item.get("reversalJournalId");
                        if (revId != null && !revId.isNull()) {
                            return Optional.of(UUID.fromString(revId.asString()));
                        }
                    } else {
                        return Optional.of(UUID.fromString(item.get("id").asString()));
                    }
                }
            }
            if (root.has("last") && root.get("last").asBoolean()) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private HttpResponse<String> send(
            String method,
            String path,
            String bearerToken,
            String idempotencyKey,
            String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(readTimeout)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (jsonBody != null) {
            builder.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }

        try {
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException ex) {
            log.warn("Ledger request timed out method={} path={}", method, path);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_LEDGER_UNAVAILABLE",
                    "Ledger service timed out");
        } catch (IOException ex) {
            log.warn("Ledger request failed due to IO error method={} path={}", method, path);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_LEDGER_UNAVAILABLE",
                    "Ledger service unavailable");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_LEDGER_UNAVAILABLE",
                    "Ledger request interrupted");
        }
    }

    private ApiException mapError(HttpResponse<String> response) {
        int status = response.statusCode();
        String errorCode = extractErrorCode(response.body());
        log.warn("Ledger returned non-success status={} errorCode={}", status, errorCode);
        if (status >= 500) {
            return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_LEDGER_UNAVAILABLE",
                    "Ledger service unavailable");
        }
        return new ApiException(HttpStatus.BAD_GATEWAY, "PAYMENT_LEDGER_REJECTED",
                "Ledger rejected the request");
    }

    private String extractErrorCode(String body) {
        if (body == null || body.isBlank()) {
            return "unknown";
        }
        try {
            JsonNode json = objectMapper.readTree(body);
            JsonNode code = json.get("code");
            if (code != null && code.isString() && !code.asString().isBlank()) {
                return sanitizeCode(code.asString());
            }
            JsonNode type = json.get("type");
            if (type != null && type.isString()) {
                String t = type.asString();
                int idx = t.lastIndexOf('/');
                return sanitizeCode(idx >= 0 ? t.substring(idx + 1) : t);
            }
        } catch (RuntimeException ignored) {
            // Do not log unparseable response body
        }
        return "unknown";
    }

    private static String sanitizeCode(String raw) {
        return raw.replaceAll("[^A-Za-z0-9._-]", "");
    }

    private JsonNode parseJson(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (RuntimeException ex) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_LEDGER_UNAVAILABLE",
                    "Invalid response from ledger service");
        }
    }

    private static Map<String, Object> posting(UUID accountId, String direction, long amountPaise) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("accountId", accountId);
        p.put("direction", direction);
        p.put("amountPaise", amountPaise);
        p.put("currency", "INR");
        return p;
    }

    private static LedgerAccount parseAccount(JsonNode node) {
        return new LedgerAccount(
                UUID.fromString(node.get("id").asString()),
                node.get("code").asString(),
                node.get("accountType").asString(),
                node.get("currency").asString().trim(),
                node.get("balancePaise").longValue()
        );
    }

    public record LedgerAccount(UUID id, String code, String accountType, String currency, long balancePaise) {
    }

    static class LedgerConflictException extends RuntimeException {
    }
}
