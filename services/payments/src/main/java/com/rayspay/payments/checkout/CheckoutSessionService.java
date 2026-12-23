package com.rayspay.payments.checkout;

import com.rayspay.payments.api.IdempotencyHelper;
import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.PaymentsProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class CheckoutSessionService {

    private static final String CREATE_METHOD = "POST";
    private static final String CREATE_PATH = "/v1/checkout/sessions";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final IdempotencyHelper idempotencyHelper;
    private final String checkoutBaseUrl;
    private final int sessionTtlMinutes;
    private final Clock clock = Clock.systemUTC();

    public CheckoutSessionService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            IdempotencyHelper idempotencyHelper,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.idempotencyHelper = idempotencyHelper;
        String rawBase = properties.getCheckout().getBaseUrl();
        this.checkoutBaseUrl = (rawBase == null || rawBase.isBlank() ? "http://127.0.0.1:3002" : rawBase.trim())
                .replaceAll("/+$", "");
        this.sessionTtlMinutes = Math.max(1, properties.getCheckout().getSessionTtlMinutes());
    }

    @Transactional
    public SessionResult createSession(
            UUID merchantId,
            String idempotencyKey,
            CreateSessionInput input) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        IdempotencyHelper.Reservation reservation = null;
        if (idempotencyKey != null) {
            Map<String, Object> canonical = new LinkedHashMap<>();
            canonical.put("amount", input.amountPaise());
            canonical.put("cancel_url", input.cancelUrl());
            canonical.put("client_reference", input.clientReference());
            canonical.put("currency", input.currency());
            canonical.put("fee_payer", input.feePayer());
            canonical.put("method", CREATE_METHOD);
            canonical.put("path", CREATE_PATH);
            canonical.put("success_url", input.successUrl());
            String requestHash = idempotencyHelper.hashCanonical(canonical);
            reservation = idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now);
            if (reservation.isReplay()) {
                return new SessionResult(reservation.replay().status(), reservation.replay().bodyJson(), true);
            }
        }

        UUID sessionId = UUID.randomUUID();
        String token = CheckoutTokenGenerator.generateToken();
        String tokenHash = CheckoutTokenGenerator.hashToken(token);
        Instant expiresAt = now.plusSeconds(sessionTtlMinutes * 60L);

        jdbcTemplate.update(
                """
                INSERT INTO checkout_sessions (
                    id, merchant_id, amount_paise, currency, status, token_hash, expires_at,
                    success_url, cancel_url, client_reference, fee_payer, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, 'open', ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                sessionId,
                merchantId,
                input.amountPaise(),
                input.currency(),
                tokenHash,
                Timestamp.from(expiresAt),
                input.successUrl(),
                input.cancelUrl(),
                input.clientReference(),
                input.feePayer(),
                Timestamp.from(now),
                Timestamp.from(now)
        );

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", sessionId);
        body.put("url", checkoutBaseUrl + "/c/" + token);
        body.put("status", "open");
        body.put("amount", input.amountPaise());
        body.put("currency", input.currency());
        body.put("fee_payer", input.feePayer());
        body.put("client_reference", input.clientReference());
        body.put("expires_at", expiresAt);
        body.put("created_at", now);

        String responseJson = objectMapper.writeValueAsString(body);
        if (reservation != null) {
            idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.CREATED.value(), responseJson);
        }
        return new SessionResult(HttpStatus.CREATED.value(), responseJson, false);
    }

    @Transactional(readOnly = true)
    public CheckoutSessionStatusResponse getSession(UUID merchantId, UUID sessionId) {
        Instant now = Instant.now(clock);
        List<CheckoutSessionStatusResponse> rows = jdbcTemplate.query(
                """
                SELECT s.id, s.status, s.payment_id, s.amount_paise, s.currency, s.fee_payer,
                       s.client_reference, s.expires_at, s.created_at, p.status AS payment_status
                FROM checkout_sessions s
                LEFT JOIN payments p ON p.id = s.payment_id
                WHERE s.id = ? AND s.merchant_id = ?
                """,
                (rs, rowNum) -> {
                    UUID paymentId = rs.getObject("payment_id", UUID.class);
                    Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
                    String effectiveStatus = CheckoutInternalService.computeEffectiveStatus(
                            rs.getString("status"),
                            paymentId,
                            rs.getString("payment_status"),
                            expiresAt,
                            now
                    );
                    return new CheckoutSessionStatusResponse(
                            rs.getObject("id", UUID.class),
                            effectiveStatus,
                            paymentId,
                            rs.getLong("amount_paise"),
                            rs.getString("currency").trim(),
                            rs.getString("fee_payer"),
                            rs.getString("client_reference"),
                            expiresAt,
                            rs.getTimestamp("created_at").toInstant()
                    );
                },
                sessionId,
                merchantId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Checkout session not found");
        }
        return rows.getFirst();
    }

    public record CreateSessionInput(
            long amountPaise,
            String currency,
            String successUrl,
            String cancelUrl,
            String clientReference,
            String feePayer
    ) {
    }

    public record CheckoutSessionStatusResponse(
            UUID id,
            String status,
            UUID payment_id,
            long amount,
            String currency,
            String fee_payer,
            String client_reference,
            Instant expires_at,
            Instant created_at
    ) {
    }

    public record SessionResult(int status, String bodyJson, boolean replayed) {
    }
}
