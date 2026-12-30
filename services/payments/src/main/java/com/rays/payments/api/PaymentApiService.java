package com.rays.payments.api;

import com.rays.payments.common.ApiException;
import com.rays.payments.domain.PaymentEntity;
import com.rays.payments.domain.PaymentRepository;
import com.rays.payments.domain.PaymentStateMachine;
import com.rays.payments.domain.PaymentStatus;
import com.rays.payments.ledger.FeeCalculator;
import com.rays.payments.ledger.LedgerOpService;
import com.rays.payments.simulator.AuthDispatchWorker;
import com.rays.payments.simulator.SimulatorClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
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
    private final LedgerOpService ledgerOpService;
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
            LedgerOpService ledgerOpService,
            SimulatorClient simulatorClient,
            AuthDispatchWorker authDispatchWorker) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.idempotencyHelper = idempotencyHelper;
        this.paymentRepository = paymentRepository;
        this.paymentStateMachine = paymentStateMachine;
        this.ledgerOpService = ledgerOpService;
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

    /**
     * Captures an authorized payment using a durable {@code ledger_ops} row so LedgerGuard HTTP
     * calls run strictly outside any database transaction. A {@code 503} response means the
     * operation remains {@code PENDING} and may still complete in the background.
     */
    public CreatePaymentResult capturePayment(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey) {
        return executeLedgerApiOp(
                merchantId, paymentId, idempotencyKey,
                LedgerOpService.OP_CAPTURE, "/capture", HttpStatus.OK.value(),
                "merchant:" + merchantId, "Payment captured", "capture:" + paymentId
        );
    }

    /**
     * Attempts automatic capture for a checkout payment using the durable {@code ledger_ops}
     * path strictly outside any DB transaction.
     */
    public boolean autoCapturePayment(UUID paymentId) {
        String leaseOwner = "auto-cap-" + UUID.randomUUID();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plusMillis(ledgerOpService.getLeaseMs());

        LedgerOpService.LedgerOpRow op = transactionTemplate.execute(status -> {
            PaymentEntity payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
            if (payment == null || !"automatic".equals(payment.getCaptureMode())) {
                return null;
            }
            List<LedgerOpService.LedgerOpRow> blocking = jdbcTemplate.query(
                    """
                    SELECT * FROM ledger_ops
                    WHERE payment_id = ? AND status IN ('PENDING', 'NEEDS_REVIEW')
                    FOR UPDATE
                    """,
                    LedgerOpService::mapRow,
                    paymentId
            );
            if (!blocking.isEmpty()) {
                LedgerOpService.LedgerOpRow existing = blocking.getFirst();
                if (!LedgerOpService.OP_CAPTURE.equals(existing.opType())
                        || !LedgerOpService.STATUS_PENDING.equals(existing.status())
                        || (existing.lockedUntil() != null && existing.lockedUntil().isAfter(now))) {
                    return null;
                }
                return reclaimLedgerOp(existing.id(), leaseOwner, leaseUntil, now);
            }
            if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
                return null;
            }
            FeeCalculator.FeeBreakdown breakdown =
                    FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());
            UUID opId = UUID.randomUUID();
            jdbcTemplate.update(
                    """
                    INSERT INTO ledger_ops (
                        id, payment_id, idempotency_key_row_id, op_type, status, actor, reason,
                        ledger_idempotency_key, amount_paise, fee_paise, total_paise, net_to_merchant_paise,
                        fee_payer, currency, retry_count, max_attempts, next_attempt_at,
                        locked_by, locked_until, created_at, updated_at
                    )
                    VALUES (?, ?, NULL, 'CAPTURE', 'PENDING', 'system:auto-capture', 'Checkout payment auto-captured',
                            ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?)
                    """,
                    opId, paymentId, "capture:" + paymentId,
                    breakdown.amountPaise(), breakdown.feePaise(), breakdown.totalPaise(), breakdown.netToMerchantPaise(),
                    breakdown.feePayer(), payment.getCurrency().trim(),
                    ledgerOpService.getDefaultMaxAttempts(), Timestamp.from(now),
                    leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now)
            );
            return jdbcTemplate.queryForObject("SELECT * FROM ledger_ops WHERE id = ?", LedgerOpService::mapRow, opId);
        });

        if (op == null) {
            return false;
        }
        return ledgerOpService.executeLeasedOp(op, leaseOwner, null) != null;
    }

    /**
     * Refunds a captured payment in full using a durable {@code ledger_ops} row so LedgerGuard
     * reversal calls run strictly outside any database transaction. A {@code 503} response means
     * the operation remains {@code PENDING} and may still complete in the background.
     */
    public CreatePaymentResult refundPayment(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey) {
        return executeLedgerApiOp(
                merchantId, paymentId, idempotencyKey,
                LedgerOpService.OP_REFUND, "/refunds", HttpStatus.CREATED.value(),
                "merchant:" + merchantId, "refund:" + paymentId, "refund:" + paymentId
        );
    }

    private CreatePaymentResult executeLedgerApiOp(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey,
            String opType,
            String pathSuffix,
            int successHttpStatus,
            String actor,
            String reason,
            String ledgerKey) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/payments/" + paymentId + pathSuffix);
        String requestHash = idempotencyHelper.hashCanonical(canonical);
        String leaseOwner = opType.toLowerCase() + "-" + UUID.randomUUID();
        Instant leaseUntil = now.plusMillis(ledgerOpService.getLeaseMs());

        LedgerClaim claim = transactionTemplate.execute(status -> {
            IdempotencyHelper.Reservation reservation =
                    idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now, leaseUntil);
            if (reservation.isReplay()) {
                return new LedgerClaim(null, null,
                        new CreatePaymentResult(
                                reservation.replay().status(), reservation.replay().bodyJson(), true));
            }

            if (reservation.resumed()) {
                List<LedgerOpService.LedgerOpRow> byIdem = jdbcTemplate.query(
                        """
                        SELECT * FROM ledger_ops
                        WHERE idempotency_key_row_id = ?
                        ORDER BY created_at DESC
                        LIMIT 1
                        FOR UPDATE
                        """,
                        LedgerOpService::mapRow,
                        reservation.keyRowId()
                );
                if (!byIdem.isEmpty()) {
                    LedgerOpService.LedgerOpRow prev = byIdem.getFirst();
                    if (LedgerOpService.STATUS_COMPLETED.equals(prev.status())) {
                        PaymentEntity p = paymentRepository.findById(paymentId).orElseThrow(
                                () -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment not found"));
                        String json = ledgerOpService.buildStoredResponseJson(prev, p);
                        idempotencyHelper.storeResponse(reservation.keyRowId(), successHttpStatus, json);
                        return new LedgerClaim(null, null, new CreatePaymentResult(successHttpStatus, json, true));
                    }
                    if (LedgerOpService.STATUS_NEEDS_REVIEW.equals(prev.status())) {
                        throw new ApiException(HttpStatus.CONFLICT, "LEDGER_OP_NEEDS_REVIEW",
                                "Ledger operation for this payment requires admin review");
                    }
                    if (LedgerOpService.STATUS_CLOSED.equals(prev.status())) {
                        throw new ApiException(HttpStatus.CONFLICT, "LEDGER_OP_CLOSED",
                                "Ledger operation for this Idempotency-Key was closed by an admin");
                    }
                    if (LedgerOpService.STATUS_PENDING.equals(prev.status())) {
                        if (prev.lockedUntil() != null && prev.lockedUntil().isAfter(now)) {
                            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                                    "Request with this Idempotency-Key is in progress", 1);
                        }
                        LedgerOpService.LedgerOpRow reclaimed = reclaimLedgerOp(prev.id(), leaseOwner, leaseUntil, now);
                        return new LedgerClaim(reclaimed, reservation.keyRowId(), null);
                    }
                }
            }

            PaymentEntity payment = lockMerchantPaymentOr404(merchantId, paymentId);

            // Check any existing blocking op (PENDING or NEEDS_REVIEW) on this payment.
            List<LedgerOpService.LedgerOpRow> blocking = jdbcTemplate.query(
                    """
                    SELECT * FROM ledger_ops
                    WHERE payment_id = ? AND status IN ('PENDING', 'NEEDS_REVIEW')
                    FOR UPDATE
                    """,
                    LedgerOpService::mapRow,
                    paymentId
            );
            if (!blocking.isEmpty()) {
                LedgerOpService.LedgerOpRow existing = blocking.getFirst();
                if (LedgerOpService.STATUS_NEEDS_REVIEW.equals(existing.status())) {
                    throw new ApiException(HttpStatus.CONFLICT, "LEDGER_OP_NEEDS_REVIEW",
                            "Ledger operation for this payment requires admin review");
                }
                if (!opType.equals(existing.opType())) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                            "Another ledger operation is already pending for this payment");
                }
                if (existing.lockedUntil() != null && existing.lockedUntil().isAfter(now)) {
                    String inProgressCode = LedgerOpService.OP_CAPTURE.equals(opType)
                            ? "CAPTURE_IN_PROGRESS" : "REFUND_IN_PROGRESS";
                    throw new ApiException(HttpStatus.CONFLICT, inProgressCode,
                            opType + " for this payment is already in progress", 1);
                }
                // Reclaim unlocked/expired PENDING op keeping its immutable saved snapshot values.
                LedgerOpService.LedgerOpRow reclaimed = reclaimLedgerOp(existing.id(), leaseOwner, leaseUntil, now);
                return new LedgerClaim(reclaimed, reservation.keyRowId(), null);
            }

            UUID captureJournalId = null;
            if (LedgerOpService.OP_CAPTURE.equals(opType)) {
                if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                            "Only authorized payments can be captured");
                }
            } else {
                if (payment.getStatus() != PaymentStatus.CAPTURED) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                            "Only captured payments can be refunded");
                }
                captureJournalId = payment.getLedgerCaptureJournalId();
                if (captureJournalId == null) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE",
                            "Payment has no capture journal to reverse");
                }
            }

            FeeCalculator.FeeBreakdown breakdown =
                    FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());
            UUID opId = UUID.randomUUID();
            jdbcTemplate.update(
                    """
                    INSERT INTO ledger_ops (
                        id, payment_id, idempotency_key_row_id, op_type, status, actor, reason,
                        ledger_idempotency_key, amount_paise, fee_paise, total_paise, net_to_merchant_paise,
                        fee_payer, currency, capture_journal_id, retry_count, max_attempts, next_attempt_at,
                        locked_by, locked_until, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?)
                    """,
                    opId, paymentId, reservation.keyRowId(), opType, actor, reason,
                    ledgerKey, breakdown.amountPaise(), breakdown.feePaise(), breakdown.totalPaise(),
                    breakdown.netToMerchantPaise(), breakdown.feePayer(), payment.getCurrency().trim(),
                    captureJournalId, ledgerOpService.getDefaultMaxAttempts(), Timestamp.from(now),
                    leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now)
            );
            LedgerOpService.LedgerOpRow created = jdbcTemplate.queryForObject(
                    "SELECT * FROM ledger_ops WHERE id = ?", LedgerOpService::mapRow, opId);
            return new LedgerClaim(created, reservation.keyRowId(), null);
        });

        if (claim == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Failed to claim ledger operation");
        }
        if (claim.replayResult() != null) {
            return claim.replayResult();
        }

        // Execute strictly outside any DB transaction using only the saved snapshot values.
        String responseJson = ledgerOpService.executeLeasedOp(claim.op(), leaseOwner, claim.idempotencyKeyRowId());
        if (responseJson == null) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                    "Ledger operation lease was superseded; retry to inspect final status", 1);
        }
        return new CreatePaymentResult(successHttpStatus, responseJson, false);
    }

    private LedgerOpService.LedgerOpRow reclaimLedgerOp(
            UUID opId, String leaseOwner, Instant leaseUntil, Instant now) {
        jdbcTemplate.update(
                """
                UPDATE ledger_ops
                SET locked_by = ?, locked_until = ?, next_attempt_at = ?, updated_at = ?
                WHERE id = ? AND status = 'PENDING'
                """,
                leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now), opId
        );
        return jdbcTemplate.queryForObject("SELECT * FROM ledger_ops WHERE id = ?", LedgerOpService::mapRow, opId);
    }

    private record LedgerClaim(
            LedgerOpService.LedgerOpRow op,
            UUID idempotencyKeyRowId,
            CreatePaymentResult replayResult
    ) {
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
