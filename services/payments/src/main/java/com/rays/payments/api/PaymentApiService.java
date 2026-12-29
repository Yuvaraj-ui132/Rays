package com.rays.payments.api;

import com.rays.payments.common.ApiException;
import com.rays.payments.domain.PaymentEntity;
import com.rays.payments.domain.PaymentRepository;
import com.rays.payments.domain.PaymentStateMachine;
import com.rays.payments.domain.PaymentStatus;
import com.rays.payments.ledger.FeeCalculator;
import com.rays.payments.ledger.LedgerAccountManager;
import com.rays.payments.ledger.LedgerClient;
import com.rays.payments.simulator.AuthDispatchWorker;
import com.rays.payments.simulator.SimulatorClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Handles idempotent payment creation, capture, refund (with LedgerGuard v1.0.1 postings),
 * tenant-isolated reads, and keyset-paginated listing.
 */
@Service
public class PaymentApiService {

    private static final String CREATE_METHOD = "POST";
    private static final String CREATE_PATH = "/v1/payments";
    private static final String DUPLICATE_REF_CONSTRAINT = "uq_payments_merchant_reference";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final IdempotencyHelper idempotencyHelper;
    private final PaymentRepository paymentRepository;
    private final PaymentStateMachine paymentStateMachine;
    private final LedgerAccountManager ledgerAccountManager;
    private final LedgerClient ledgerClient;
    private final SimulatorClient simulatorClient;
    private final AuthDispatchWorker authDispatchWorker;
    private final Clock clock = Clock.systemUTC();

    public PaymentApiService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            IdempotencyHelper idempotencyHelper,
            PaymentRepository paymentRepository,
            PaymentStateMachine paymentStateMachine,
            LedgerAccountManager ledgerAccountManager,
            LedgerClient ledgerClient,
            SimulatorClient simulatorClient,
            AuthDispatchWorker authDispatchWorker) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.idempotencyHelper = idempotencyHelper;
        this.paymentRepository = paymentRepository;
        this.paymentStateMachine = paymentStateMachine;
        this.ledgerAccountManager = ledgerAccountManager;
        this.ledgerClient = ledgerClient;
        this.simulatorClient = simulatorClient;
        this.authDispatchWorker = authDispatchWorker;
    }

    @Transactional
    public CreatePaymentResult createPayment(
            UUID merchantId,
            String idempotencyKey,
            CreatePaymentInput input) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        String requestHash = idempotencyHelper.hashCanonical(canonicalCreateFields(input));
        IdempotencyHelper.Reservation reservation =
                idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now);
        if (reservation.isReplay()) {
            return new CreatePaymentResult(
                    reservation.replay().status(), reservation.replay().bodyJson(), true);
        }

        UUID paymentId = UUID.randomUUID();
        FeeCalculator.FeeBreakdown breakdown =
                FeeCalculator.calculateBreakdown(input.amountPaise(), input.feePayer());
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO payments (
                        id, merchant_id, merchant_reference, amount_paise, currency, status,
                        fee_payer, customer_fee_paise, capture_mode, version, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'manual', 0, ?, ?)
                    """,
                    paymentId,
                    merchantId,
                    input.merchantReference(),
                    input.amountPaise(),
                    input.currency(),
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
                "merchant:" + merchantId,
                PaymentStatus.CREATED.dbValue(),
                "Payment created",
                Timestamp.from(now)
        );

        UUID eventId = UUID.randomUUID();
        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("eventId", eventId);
        outboxPayload.put("paymentId", paymentId);
        outboxPayload.put("merchantId", merchantId);
        outboxPayload.put("amountPaise", input.amountPaise());
        outboxPayload.put("feePaise", breakdown.feePaise());
        outboxPayload.put("totalPaise", breakdown.totalPaise());
        outboxPayload.put("netToMerchantPaise", breakdown.netToMerchantPaise());
        outboxPayload.put("feePayer", breakdown.feePayer());
        outboxPayload.put("currency", input.currency());
        outboxPayload.put("status", PaymentStatus.CREATED.dbValue());
        outboxPayload.put("occurredAt", now);
        outboxPayload.put("createdAt", now);
        insertOutboxEvent(eventId, paymentId, "payment.created", outboxPayload, now);

        PaymentResponse response = new PaymentResponse(
                paymentId,
                PaymentStatus.CREATED.dbValue(),
                input.amountPaise(),
                input.currency(),
                input.merchantReference(),
                now,
                breakdown.feePaise(),
                breakdown.totalPaise(),
                breakdown.netToMerchantPaise(),
                breakdown.feePayer()
        );
        String responseJson = objectMapper.writeValueAsString(response);
        idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.CREATED.value(), responseJson);

        return new CreatePaymentResult(HttpStatus.CREATED.value(), responseJson, false);
    }

    /**
     * Commits a durable {@code auth_dispatch_requests} row in a short DB transaction,
     * then calls the simulator strictly outside any database transaction.
     * On failure, schedules automatic retry via {@link AuthDispatchWorker} and releases
     * the uncommitted idempotency reservation so callers can retry with the same key.
     */
    public CreatePaymentResult confirmPayment(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey,
            String scenario,
            String requestId) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/payments/" + paymentId + "/confirm");
        canonical.put("testScenario", scenario);
        String requestHash = idempotencyHelper.hashCanonical(canonical);
        String safeRequestId = (requestId == null || requestId.isBlank())
                ? UUID.randomUUID().toString()
                : requestId.trim();
        String leaseOwner = "confirm-" + UUID.randomUUID();
        Instant leaseUntil = now.plusMillis(authDispatchWorker.getLeaseMs());

        ConfirmIntent intent = transactionTemplate.execute(status -> {
            IdempotencyHelper.Reservation reservation =
                    idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now, leaseUntil);
            if (reservation.isReplay()) {
                return new ConfirmIntent(null, 0L, null, false, false,
                        new CreatePaymentResult(
                                reservation.replay().status(), reservation.replay().bodyJson(), true));
            }

            PaymentEntity payment = lockMerchantPaymentOr404(merchantId, paymentId);
            if (payment.getStatus() != PaymentStatus.CREATED) {
                if (reservation.resumed()) {
                    // Crashed after intent/dispatch committed; if already dispatched or authorized,
                    // finalize the idempotency row with 202 instead of a spurious 409.
                    List<String> dispStatuses = jdbcTemplate.query(
                            "SELECT status FROM auth_dispatch_requests WHERE payment_id = ?",
                            (rs, rowNum) -> rs.getString("status"),
                            paymentId
                    );
                    if (payment.getStatus() == PaymentStatus.AUTHORIZED
                            || (!dispStatuses.isEmpty() && "DISPATCHED".equals(dispStatuses.getFirst()))) {
                        return new ConfirmIntent(reservation.keyRowId(), 0L, safeRequestId, false, true, null);
                    }
                }
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                        "Only created payments can be confirmed");
            }

            FeeCalculator.FeeBreakdown confirmBreakdown =
                    FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());

            int inserted = jdbcTemplate.update(
                    """
                    INSERT INTO auth_dispatch_requests (
                        payment_id, merchant_id, amount_paise, scenario, request_id,
                        status, retry_count, max_attempts, next_attempt_at,
                        locked_by, locked_until, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (payment_id) DO NOTHING
                    """,
                    paymentId, merchantId, confirmBreakdown.totalPaise(), scenario, safeRequestId,
                    authDispatchWorker.getDefaultMaxAttempts(), Timestamp.from(now),
                    leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now)
            );

            if (inserted == 1) {
                return new ConfirmIntent(reservation.keyRowId(), confirmBreakdown.totalPaise(),
                        safeRequestId, true, false, null);
            }

            // Existing dispatch row: either already dispatched, actively leased, or awaiting retry.
            Map<String, Object> existing = jdbcTemplate.queryForMap(
                    """
                    SELECT status, scenario, request_id, amount_paise, locked_until
                    FROM auth_dispatch_requests
                    WHERE payment_id = ?
                    FOR UPDATE
                    """,
                    paymentId
            );
            String dStatus = (String) existing.get("status");
            String dReqId = (String) existing.get("request_id");
            long dAmount = ((Number) existing.get("amount_paise")).longValue();
            Timestamp dLockedUntilTs = (Timestamp) existing.get("locked_until");
            Instant dLockedUntil = dLockedUntilTs == null ? null : dLockedUntilTs.toInstant();

            if ("DISPATCHED".equals(dStatus)) {
                return new ConfirmIntent(reservation.keyRowId(), dAmount, dReqId, false, true, null);
            }
            if ("PENDING".equals(dStatus) && dLockedUntil != null && dLockedUntil.isAfter(now)) {
                // Another worker currently holds an active lease to dispatch this payment.
                return new ConfirmIntent(reservation.keyRowId(), dAmount, dReqId, false, true, null);
            }

            // Reclaim unlocked / expired / dead-lettered dispatch row for immediate retry.
            jdbcTemplate.update(
                    """
                    UPDATE auth_dispatch_requests
                    SET status = 'PENDING', scenario = ?, amount_paise = ?,
                        locked_by = ?, locked_until = ?, next_attempt_at = ?, updated_at = ?
                    WHERE payment_id = ?
                    """,
                    scenario, confirmBreakdown.totalPaise(),
                    leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now),
                    paymentId
            );
            return new ConfirmIntent(reservation.keyRowId(), confirmBreakdown.totalPaise(),
                    dReqId, true, false, null);
        });

        if (intent == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Failed to confirm payment");
        }
        if (intent.replayResult() != null) {
            return intent.replayResult();
        }

        if (intent.shouldDispatch()) {
            try {
                simulatorClient.requestAuthorization(paymentId, intent.totalPaise(), scenario, intent.requestId());
                authDispatchWorker.markDispatchedIfOwned(paymentId, leaseOwner);
            } catch (RuntimeException ex) {
                String errCode = ex instanceof ApiException api ? api.getCode() : "processor_unavailable";
                transactionTemplate.executeWithoutResult(status -> {
                    jdbcTemplate.update(
                            """
                            UPDATE auth_dispatch_requests
                            SET retry_count = retry_count + 1, next_attempt_at = ?, last_error = ?,
                                locked_by = NULL, locked_until = NULL, updated_at = ?
                            WHERE payment_id = ? AND status = 'PENDING' AND locked_by = ?
                            """,
                            Timestamp.from(Instant.now(clock).plusMillis(500L)),
                            errCode,
                            Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                            paymentId, leaseOwner
                    );
                    jdbcTemplate.update(
                            "DELETE FROM idempotency_keys WHERE id = ? AND response_status IS NULL",
                            intent.idempotencyKeyRowId()
                    );
                });
                throw ex;
            }
        }

        ConfirmResponse response = new ConfirmResponse(
                paymentId,
                PaymentStatus.CREATED.dbValue(),
                "authorization requested"
        );
        String responseJson = objectMapper.writeValueAsString(response);
        transactionTemplate.executeWithoutResult(status ->
                idempotencyHelper.storeResponse(intent.idempotencyKeyRowId(), HttpStatus.ACCEPTED.value(), responseJson));

        return new CreatePaymentResult(HttpStatus.ACCEPTED.value(), responseJson, false);
    }

    private record ConfirmIntent(
            UUID idempotencyKeyRowId,
            long totalPaise,
            String requestId,
            boolean shouldDispatch,
            boolean alreadyDispatchedOrLeased,
            CreatePaymentResult replayResult
    ) {
    }

    @Transactional
    public CreatePaymentResult capturePayment(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/payments/" + paymentId + "/capture");
        String requestHash = idempotencyHelper.hashCanonical(canonical);

        IdempotencyHelper.Reservation reservation =
                idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now);
        if (reservation.isReplay()) {
            return new CreatePaymentResult(
                    reservation.replay().status(), reservation.replay().bodyJson(), true);
        }

        PaymentEntity payment = lockMerchantPaymentOr404(merchantId, paymentId);
        if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                    "Only authorized payments can be captured");
        }

        CaptureOutcome outcome = executeCapture(payment, "merchant:" + merchantId, "Payment captured");

        CaptureResponse response = new CaptureResponse(
                paymentId,
                PaymentStatus.CAPTURED.dbValue(),
                outcome.breakdown().amountPaise(),
                outcome.breakdown().feePaise(),
                outcome.breakdown().netToMerchantPaise(),
                payment.getCurrency().trim(),
                payment.getMerchantReference(),
                outcome.captureJournalId(),
                payment.getUpdatedAt(),
                outcome.breakdown().totalPaise(),
                outcome.breakdown().netToMerchantPaise(),
                outcome.breakdown().feePayer()
        );
        String responseJson = objectMapper.writeValueAsString(response);
        idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.OK.value(), responseJson);

        return new CreatePaymentResult(HttpStatus.OK.value(), responseJson, false);
    }

    /**
     * Attempts automatic capture for a checkout payment in a fresh transaction after the
     * {@code authorized} callback has committed. Reuses the exact same capture logic and
     * deterministic LedgerGuard idempotency key {@code capture:<paymentId>}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean autoCapturePayment(UUID paymentId) {
        PaymentEntity payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.AUTHORIZED) {
            return false;
        }
        if (!"automatic".equals(payment.getCaptureMode())) {
            return false;
        }
        executeCapture(payment, "system:auto-capture", "Checkout payment auto-captured");
        return true;
    }

    private CaptureOutcome executeCapture(PaymentEntity payment, String actor, String reason) {
        UUID paymentId = payment.getId();
        UUID merchantId = payment.getMerchantId();
        FeeCalculator.FeeBreakdown breakdown =
                FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());

        LedgerAccountManager.GlobalAccounts globals = ledgerAccountManager.getOrEnsureGlobalAccounts();
        UUID merchantAccountId = ledgerAccountManager.ensureMerchantAccount(merchantId);

        UUID captureJournalId = ledgerClient.postCaptureJournal(
                paymentId,
                globals.clearingAccountId(),
                merchantAccountId,
                globals.feesAccountId(),
                breakdown.totalPaise(),
                breakdown.feePaise()
        );

        payment.setLedgerCaptureJournalId(captureJournalId);
        paymentStateMachine.transition(payment, PaymentStatus.CAPTURED, actor, reason);

        jdbcTemplate.update(
                """
                UPDATE checkout_sessions
                SET status = 'completed', updated_at = ?
                WHERE payment_id = ? AND status = 'open'
                """,
                Timestamp.from(payment.getUpdatedAt()),
                paymentId
        );

        UUID eventId = UUID.randomUUID();
        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("eventId", eventId);
        outboxPayload.put("paymentId", paymentId);
        outboxPayload.put("merchantId", merchantId);
        outboxPayload.put("amountPaise", breakdown.amountPaise());
        outboxPayload.put("feePaise", breakdown.feePaise());
        outboxPayload.put("netPaise", breakdown.netToMerchantPaise());
        outboxPayload.put("totalPaise", breakdown.totalPaise());
        outboxPayload.put("netToMerchantPaise", breakdown.netToMerchantPaise());
        outboxPayload.put("feePayer", breakdown.feePayer());
        outboxPayload.put("currency", payment.getCurrency().trim());
        outboxPayload.put("status", PaymentStatus.CAPTURED.dbValue());
        outboxPayload.put("ledgerCaptureJournalId", captureJournalId);
        outboxPayload.put("occurredAt", payment.getUpdatedAt());
        outboxPayload.put("createdAt", payment.getUpdatedAt());
        insertOutboxEvent(eventId, paymentId, "payment.captured", outboxPayload, payment.getUpdatedAt());

        return new CaptureOutcome(breakdown, captureJournalId);
    }

    private record CaptureOutcome(FeeCalculator.FeeBreakdown breakdown, UUID captureJournalId) {
    }

    @Transactional
    public CreatePaymentResult refundPayment(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/payments/" + paymentId + "/refunds");
        String requestHash = idempotencyHelper.hashCanonical(canonical);

        IdempotencyHelper.Reservation reservation =
                idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now);
        if (reservation.isReplay()) {
            return new CreatePaymentResult(
                    reservation.replay().status(), reservation.replay().bodyJson(), true);
        }

        PaymentEntity payment = lockMerchantPaymentOr404(merchantId, paymentId);
        if (payment.getStatus() != PaymentStatus.CAPTURED) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                    "Only captured payments can be refunded");
        }
        UUID captureJournalId = payment.getLedgerCaptureJournalId();
        if (captureJournalId == null) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                    "Payment has no capture journal to reverse");
        }

        FeeCalculator.FeeBreakdown refundBreakdown =
                FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());

        UUID refundJournalId = ledgerClient.reverseJournal(paymentId, captureJournalId);

        payment.setLedgerRefundJournalId(refundJournalId);
        paymentStateMachine.transition(payment, PaymentStatus.REFUNDED, "merchant:" + merchantId, "Payment refunded");

        UUID eventId = UUID.randomUUID();
        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("eventId", eventId);
        outboxPayload.put("paymentId", paymentId);
        outboxPayload.put("merchantId", merchantId);
        outboxPayload.put("amountPaise", payment.getAmountPaise());
        outboxPayload.put("feePaise", refundBreakdown.feePaise());
        outboxPayload.put("totalPaise", refundBreakdown.totalPaise());
        outboxPayload.put("netToMerchantPaise", refundBreakdown.netToMerchantPaise());
        outboxPayload.put("feePayer", refundBreakdown.feePayer());
        outboxPayload.put("currency", payment.getCurrency().trim());
        outboxPayload.put("status", PaymentStatus.REFUNDED.dbValue());
        outboxPayload.put("ledgerCaptureJournalId", captureJournalId);
        outboxPayload.put("ledgerRefundJournalId", refundJournalId);
        outboxPayload.put("occurredAt", payment.getUpdatedAt());
        outboxPayload.put("createdAt", payment.getUpdatedAt());
        insertOutboxEvent(eventId, paymentId, "payment.refunded", outboxPayload, payment.getUpdatedAt());

        RefundResponse response = new RefundResponse(
                paymentId,
                PaymentStatus.REFUNDED.dbValue(),
                payment.getAmountPaise(),
                payment.getCurrency().trim(),
                payment.getMerchantReference(),
                captureJournalId,
                refundJournalId,
                payment.getUpdatedAt(),
                refundBreakdown.totalPaise(),
                refundBreakdown.feePaise(),
                refundBreakdown.netToMerchantPaise(),
                refundBreakdown.feePayer()
        );
        String responseJson = objectMapper.writeValueAsString(response);
        idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.CREATED.value(), responseJson);

        return new CreatePaymentResult(HttpStatus.CREATED.value(), responseJson, false);
    }

    @Transactional(readOnly = true)
    public PaymentResponse getPayment(UUID merchantId, UUID paymentId) {
        List<PaymentResponse> rows = jdbcTemplate.query(
                """
                SELECT id, status, amount_paise, currency, merchant_reference, created_at, fee_payer
                FROM payments
                WHERE id = ? AND merchant_id = ?
                """,
                PaymentApiService::mapPaymentResponse,
                paymentId,
                merchantId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment not found");
        }
        return rows.getFirst();
    }

    @Transactional(readOnly = true)
    public PaymentPageResponse listPayments(
            UUID merchantId,
            PaymentStatus statusFilter,
            int limit,
            PaymentCursor cursor) {
        StringBuilder sql = new StringBuilder(
                """
                SELECT id, status, amount_paise, currency, merchant_reference, created_at, fee_payer
                FROM payments
                WHERE merchant_id = ?
                """
        );
        List<Object> params = new ArrayList<>();
        params.add(merchantId);

        if (statusFilter != null) {
            sql.append(" AND status = ?");
            params.add(statusFilter.dbValue());
        }
        if (cursor != null) {
            sql.append(" AND (created_at < ? OR (created_at = ? AND id < ?))");
            Timestamp ts = Timestamp.from(cursor.createdAt());
            params.add(ts);
            params.add(ts);
            params.add(cursor.id());
        }

        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
        params.add(limit + 1);

        List<PaymentResponse> rows = jdbcTemplate.query(sql.toString(), PaymentApiService::mapPaymentResponse, params.toArray());
        boolean hasMore = rows.size() > limit;
        List<PaymentResponse> page = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            PaymentResponse last = page.getLast();
            nextCursor = new PaymentCursor(last.createdAt(), last.id()).encode();
        }
        return new PaymentPageResponse(page, nextCursor, hasMore);
    }

    private PaymentEntity lockMerchantPaymentOr404(UUID merchantId, UUID paymentId) {
        PaymentEntity payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment not found"));
        if (!merchantId.equals(payment.getMerchantId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment not found");
        }
        return payment;
    }

    private void insertOutboxEvent(
            UUID eventId,
            UUID paymentId,
            String eventType,
            Map<String, Object> outboxPayload,
            Instant now) {
        String outboxJson = objectMapper.writeValueAsString(outboxPayload);
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, next_attempt_at, created_at)
                VALUES (?, 'PAYMENT', ?, ?, ?::jsonb, 'PENDING', 0, ?, ?)
                """,
                eventId,
                paymentId,
                eventType,
                outboxJson,
                Timestamp.from(now),
                Timestamp.from(now)
        );
    }

    private static Map<String, Object> canonicalCreateFields(CreatePaymentInput input) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("amountPaise", input.amountPaise());
        canonical.put("currency", input.currency());
        canonical.put("feePayer", input.feePayer());
        canonical.put("merchantReference", input.merchantReference());
        canonical.put("method", CREATE_METHOD);
        canonical.put("path", CREATE_PATH);
        return canonical;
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

    private static PaymentResponse mapPaymentResponse(ResultSet rs, int rowNum) throws SQLException {
        long amountPaise = rs.getLong("amount_paise");
        String feePayer = rs.getString("fee_payer");
        FeeCalculator.FeeBreakdown b = FeeCalculator.calculateBreakdown(amountPaise, feePayer);
        return new PaymentResponse(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                amountPaise,
                rs.getString("currency").trim(),
                rs.getString("merchant_reference"),
                rs.getTimestamp("created_at").toInstant(),
                b.feePaise(),
                b.totalPaise(),
                b.netToMerchantPaise(),
                b.feePayer()
        );
    }

    public record CreatePaymentResult(int status, String bodyJson, boolean replayed) {
    }
}
