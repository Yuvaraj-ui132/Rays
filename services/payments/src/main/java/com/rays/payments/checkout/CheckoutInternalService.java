package com.rays.payments.checkout;

import com.rays.payments.common.ApiException;
import com.rays.payments.domain.PaymentStatus;
import com.rays.payments.ledger.FeeCalculator;
import com.rays.payments.simulator.AuthDispatchWorker;
import com.rays.payments.simulator.SimulatorClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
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
public class CheckoutInternalService {

    private static final String DUPLICATE_REF_CONSTRAINT = "uq_payments_merchant_reference";
    public static final List<String> ALLOWED_METHODS = List.of("card", "upi", "netbanking");
    private static final Map<String, String> OUTCOME_TO_SCENARIO = Map.of(
            "approve", "success",
            "decline", "insufficient_funds",
            "timeout", "bank_timeout"
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final CheckoutSessionRepository sessionRepository;
    private final PaymentLinkRepository paymentLinkRepository;
    private final SimulatorClient simulatorClient;
    private final AuthDispatchWorker authDispatchWorker;
    private final ObjectMapper objectMapper;
    private final Clock clock = Clock.systemUTC();

    public CheckoutInternalService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            CheckoutSessionRepository sessionRepository,
            PaymentLinkRepository paymentLinkRepository,
            SimulatorClient simulatorClient,
            AuthDispatchWorker authDispatchWorker,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.sessionRepository = sessionRepository;
        this.paymentLinkRepository = paymentLinkRepository;
        this.simulatorClient = simulatorClient;
        this.authDispatchWorker = authDispatchWorker;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> lookupByToken(String token) {
        String tokenHash = CheckoutTokenGenerator.hashToken(token);
        Instant now = Instant.now(clock);
        List<SessionLookupRow> rows = jdbcTemplate.query(
                """
                SELECT s.id, s.status, s.amount_paise, s.currency, s.fee_payer, s.expires_at,
                       s.payment_id, s.success_url, s.cancel_url, s.client_reference,
                       COALESCE(NULLIF(TRIM(m.display_name), ''), m.name) AS merchant_display_name,
                       m.disabled_at AS merchant_disabled_at,
                       p.status AS payment_status, p.failure_reason
                FROM checkout_sessions s
                JOIN merchants m ON m.id = s.merchant_id
                LEFT JOIN payments p ON p.id = s.payment_id
                WHERE s.token_hash = ?
                """,
                (rs, rowNum) -> {
                    Timestamp disabledTs = rs.getTimestamp("merchant_disabled_at");
                    return new SessionLookupRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("status"),
                            rs.getLong("amount_paise"),
                            rs.getString("currency").trim(),
                            rs.getString("fee_payer"),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getObject("payment_id", UUID.class),
                            rs.getString("success_url"),
                            rs.getString("cancel_url"),
                            rs.getString("client_reference"),
                            rs.getString("merchant_display_name"),
                            disabledTs != null,
                            rs.getString("payment_status"),
                            rs.getString("failure_reason")
                    );
                },
                tokenHash
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Checkout session not found");
        }
        SessionLookupRow row = rows.getFirst();
        if (row.merchantDisabled() && row.paymentId() == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Checkout session not found");
        }
        FeeCalculator.FeeBreakdown breakdown = FeeCalculator.calculateBreakdown(row.amountPaise(), row.feePayer());
        String effectiveStatus = computeEffectiveStatus(row.status(), row.paymentId(), row.paymentStatus(), row.expiresAt(), now);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", effectiveStatus);
        result.put("amount", breakdown.amountPaise());
        result.put("fee", breakdown.customerFeePaise());
        result.put("total", breakdown.totalPaise());
        result.put("feePayer", breakdown.feePayer());
        result.put("currency", row.currency());
        result.put("merchantDisplayName", row.merchantDisplayName());
        result.put("expiresAt", row.expiresAt());
        result.put("allowedMethods", ALLOWED_METHODS);
        result.put("clientReference", row.clientReference());
        result.put("paymentStatus", row.paymentStatus());
        result.put("failureReason", row.failureReason());
        result.put("successUrl", row.successUrl());
        result.put("cancelUrl", row.cancelUrl());
        return result;
    }

    /**
     * Atomically creates the checkout payment and durable {@code auth_dispatch_requests} row
     * in a short DB transaction, then calls the simulator strictly outside any transaction.
     * Concurrent calls see {@code session.payment_id != null} immediately and replay {@code 200}.
     */
    public Map<String, Object> startPayment(String token, String method, String outcome, String requestId) {
        if (!ALLOWED_METHODS.contains(method)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid payment method");
        }
        String scenario = OUTCOME_TO_SCENARIO.get(outcome);
        if (scenario == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid outcome");
        }

        String tokenHash = CheckoutTokenGenerator.hashToken(token);
        String safeRequestId = (requestId == null || requestId.isBlank())
                ? UUID.randomUUID().toString()
                : requestId.trim();
        String leaseOwner = "checkout-" + UUID.randomUUID();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plusMillis(authDispatchWorker.getLeaseMs());

        StartIntent intent = transactionTemplate.execute(status -> {
            // If this session belongs to a payment link (immutable column), lock the parent link
            // BEFORE locking checkout_sessions to match PaymentLinkService's deadlock-free lock order:
            // payment_links (FOR UPDATE) -> checkout_sessions (FOR UPDATE) -> merchants (FOR SHARE).
            List<UUID> linkIdRows = jdbcTemplate.query(
                    "SELECT payment_link_id FROM checkout_sessions WHERE token_hash = ?",
                    (rs, rowNum) -> rs.getObject("payment_link_id", UUID.class),
                    tokenHash
            );
            UUID parentLinkId = linkIdRows.isEmpty() ? null : linkIdRows.getFirst();
            PaymentLinkEntity parentLink = null;
            if (parentLinkId != null) {
                parentLink = paymentLinkRepository.findByIdForUpdate(parentLinkId).orElse(null);
            }

            CheckoutSessionEntity session = sessionRepository.findByTokenHashForUpdate(tokenHash)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Checkout session not found"));

            // If already linked to a payment, return the existing state idempotently (no second payment).
            if (session.getPaymentId() != null) {
                String pStatus = jdbcTemplate.queryForObject(
                        "SELECT status FROM payments WHERE id = ?", String.class, session.getPaymentId());
                Map<String, Object> replay = new LinkedHashMap<>();
                replay.put("status", computeEffectiveStatus(session.getStatus(), session.getPaymentId(), pStatus, session.getExpiresAt(), now));
                replay.put("paymentStatus", pStatus);
                replay.put("replayed", true);
                return new StartIntent(null, 0L, null, replay);
            }

            // Re-validate parent payment link before creating a new payment on an unpaid session.
            if (parentLink != null) {
                if ("paid".equals(parentLink.getStatus()) || parentLink.getPaidPaymentId() != null) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_LINK_ALREADY_PAID",
                            "This payment link has already been paid");
                }
                List<UUID> otherPaid = jdbcTemplate.query(
                        """
                        SELECT p.id
                        FROM checkout_sessions cs
                        JOIN payments p ON p.id = cs.payment_id
                        WHERE cs.payment_link_id = ?
                          AND p.status IN ('authorized', 'captured', 'refunded')
                        LIMIT 1
                        """,
                        (rs, rowNum) -> rs.getObject("id", UUID.class),
                        parentLink.getId()
                );
                if (!otherPaid.isEmpty()) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_LINK_ALREADY_PAID",
                            "This payment link has already been paid");
                }
                if ("deactivated".equals(parentLink.getStatus()) || parentLink.getDeactivatedAt() != null) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_LINK_DEACTIVATED",
                            "This payment link has been deactivated");
                }
                if (!parentLink.getExpiresAt().isAfter(now)) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_LINK_EXPIRED",
                            "This payment link has expired");
                }
                if (!session.getId().equals(parentLink.getActiveCheckoutSessionId())) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_LINK_ATTEMPT_IN_PROGRESS",
                            "This checkout attempt is no longer active");
                }
            }

            if ("open".equals(session.getStatus()) && !session.getExpiresAt().isAfter(now)) {
                session.setStatus("expired");
                session.setUpdatedAt(now);
                sessionRepository.save(session);
                throw new ApiException(HttpStatus.CONFLICT, "SESSION_EXPIRED", "Checkout session has expired");
            }
            if (!"open".equals(session.getStatus())) {
                throw new ApiException(HttpStatus.CONFLICT, "SESSION_NOT_OPEN", "Checkout session is not open");
            }

            // Reject unpaid checkout sessions belonging to disabled merchants (generic 404).
            // FOR SHARE serializes against concurrent admin disable operations.
            List<Timestamp> disabledRows = jdbcTemplate.query(
                    "SELECT disabled_at FROM merchants WHERE id = ? FOR SHARE",
                    (rs, rowNum) -> rs.getTimestamp("disabled_at"),
                    session.getMerchantId()
            );
            if (disabledRows.isEmpty() || disabledRows.getFirst() != null) {
                throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Checkout session not found");
            }

            FeeCalculator.FeeBreakdown breakdown =
                    FeeCalculator.calculateBreakdown(session.getAmountPaise(), session.getFeePayer());

            UUID paymentId = UUID.randomUUID();
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO payments (
                            id, merchant_id, merchant_reference, amount_paise, currency, status,
                            fee_payer, customer_fee_paise, capture_mode, version, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'automatic', 0, ?, ?)
                        """,
                        paymentId,
                        session.getMerchantId(),
                        session.getClientReference(),
                        session.getAmountPaise(),
                        session.getCurrency().trim(),
                        PaymentStatus.CREATED.dbValue(),
                        breakdown.feePayer(),
                        breakdown.customerFeePaise(),
                        Timestamp.from(now),
                        Timestamp.from(now)
                );
            } catch (DataIntegrityViolationException ex) {
                if (isDuplicateMerchantReference(ex)) {
                    throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_MERCHANT_REFERENCE",
                            "merchantReference already exists for this merchant");
                }
                throw ex;
            }

            jdbcTemplate.update(
                    """
                    INSERT INTO payment_events (id, payment_id, actor, from_status, to_status, reason, created_at)
                    VALUES (?, ?, ?, NULL, ?, ?, ?)
                    """,
                    UUID.randomUUID(),
                    paymentId,
                    "checkout:" + session.getId(),
                    PaymentStatus.CREATED.dbValue(),
                    "Checkout payment started (" + method + ")",
                    Timestamp.from(now)
            );

            UUID eventId = UUID.randomUUID();
            Map<String, Object> outboxPayload = new LinkedHashMap<>();
            outboxPayload.put("eventId", eventId);
            outboxPayload.put("paymentId", paymentId);
            outboxPayload.put("merchantId", session.getMerchantId());
            outboxPayload.put("amountPaise", breakdown.amountPaise());
            outboxPayload.put("feePaise", breakdown.feePaise());
            outboxPayload.put("totalPaise", breakdown.totalPaise());
            outboxPayload.put("netToMerchantPaise", breakdown.netToMerchantPaise());
            outboxPayload.put("feePayer", breakdown.feePayer());
            outboxPayload.put("currency", session.getCurrency().trim());
            outboxPayload.put("status", PaymentStatus.CREATED.dbValue());
            outboxPayload.put("occurredAt", now);
            outboxPayload.put("createdAt", now);

            jdbcTemplate.update(
                    """
                    INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, next_attempt_at, created_at)
                    VALUES (?, 'PAYMENT', ?, 'payment.created', ?::jsonb, 'PENDING', 0, ?, ?)
                    """,
                    eventId,
                    paymentId,
                    objectMapper.writeValueAsString(outboxPayload),
                    Timestamp.from(now),
                    Timestamp.from(now)
            );

            jdbcTemplate.update(
                    """
                    INSERT INTO auth_dispatch_requests (
                        payment_id, merchant_id, amount_paise, scenario, request_id,
                        status, retry_count, max_attempts, next_attempt_at,
                        locked_by, locked_until, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?, ?, ?)
                    """,
                    paymentId, session.getMerchantId(), breakdown.totalPaise(), scenario, safeRequestId,
                    authDispatchWorker.getDefaultMaxAttempts(), Timestamp.from(now),
                    leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now)
            );

            session.setPaymentId(paymentId);
            session.setUpdatedAt(now);
            sessionRepository.save(session);

            return new StartIntent(paymentId, breakdown.totalPaise(), safeRequestId, null);
        });

        if (intent == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Failed to start checkout payment");
        }
        if (intent.replayResult() != null) {
            return intent.replayResult();
        }

        // Call simulator strictly outside any database transaction.
        try {
            simulatorClient.requestAuthorization(intent.paymentId(), intent.totalPaise(), scenario, intent.requestId());
            authDispatchWorker.markDispatchedIfOwned(intent.paymentId(), leaseOwner);
        } catch (RuntimeException ex) {
            String errCode = ex instanceof ApiException api ? api.getCode() : "processor_unavailable";
            authDispatchWorker.markRetryIfOwned(
                    intent.paymentId(), leaseOwner, 1, Instant.now(clock).plusMillis(500L), errCode);
            throw ex;
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "processing");
        res.put("paymentStatus", PaymentStatus.CREATED.dbValue());
        res.put("replayed", false);
        return res;
    }

    private record StartIntent(
            UUID paymentId,
            long totalPaise,
            String requestId,
            Map<String, Object> replayResult
    ) {
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getStatus(String token) {
        Map<String, Object> lookup = lookupByToken(token);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", lookup.get("status"));
        result.put("paymentStatus", lookup.get("paymentStatus"));
        result.put("failureReason", lookup.get("failureReason"));
        result.put("amount", lookup.get("amount"));
        result.put("fee", lookup.get("fee"));
        result.put("total", lookup.get("total"));
        result.put("feePayer", lookup.get("feePayer"));
        result.put("currency", lookup.get("currency"));
        result.put("expiresAt", lookup.get("expiresAt"));
        result.put("successUrl", lookup.get("successUrl"));
        result.put("cancelUrl", lookup.get("cancelUrl"));
        return result;
    }

    static String computeEffectiveStatus(
            String sessionStatus,
            UUID paymentId,
            String paymentStatus,
            Instant expiresAt,
            Instant now) {
        if ("completed".equals(sessionStatus) || "cancelled".equals(sessionStatus) || "expired".equals(sessionStatus)) {
            if ("failed".equals(paymentStatus)) {
                return "failed";
            }
            return sessionStatus;
        }
        if (paymentId == null) {
            return !expiresAt.isAfter(now) ? "expired" : "open";
        }
        if ("captured".equals(paymentStatus) || "refunded".equals(paymentStatus)) {
            return "completed";
        }
        if ("failed".equals(paymentStatus)) {
            return "failed";
        }
        return "processing";
    }

    private static boolean isDuplicateMerchantReference(DataIntegrityViolationException ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String msg = cursor.getMessage();
            if (msg != null && msg.contains(DUPLICATE_REF_CONSTRAINT)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private record SessionLookupRow(
            UUID id,
            String status,
            long amountPaise,
            String currency,
            String feePayer,
            Instant expiresAt,
            UUID paymentId,
            String successUrl,
            String cancelUrl,
            String clientReference,
            String merchantDisplayName,
            boolean merchantDisabled,
            String paymentStatus,
            String failureReason
    ) {
    }
}
