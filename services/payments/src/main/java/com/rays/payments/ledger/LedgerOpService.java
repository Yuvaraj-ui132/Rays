package com.rays.payments.ledger;

import com.rays.payments.api.CaptureResponse;
import com.rays.payments.api.IdempotencyHelper;
import com.rays.payments.api.RefundResponse;
import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.domain.PaymentEntity;
import com.rays.payments.domain.PaymentRepository;
import com.rays.payments.domain.PaymentStateMachine;
import com.rays.payments.domain.PaymentStatus;
import com.rays.payments.merchant.AdminAuditLogService;
import com.rays.payments.webhook.OutboxRelay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Orchestrates durable, non-transactional {@code ledger_ops} for capture, auto-capture, and refund.
 *
 * <p>Every retry sends the exact values saved in {@code ledger_ops} at claim time (amount, fee,
 * total, net, fee payer, currency, account IDs, ledger idempotency key, reason, and checkpointed
 * {@code reversal_request_id}). Unknown outcomes never become {@code FAILED}: after {@code max_attempts}
 * (or on unexpected {@code 409} / permanent error after a reversal request exists), ops move to
 * {@code NEEDS_REVIEW}, which keeps blocking new operations on the same payment until reviewed
 * and retried by an admin.</p>
 */
@Service
public class LedgerOpService {

    private static final Logger log = LoggerFactory.getLogger(LedgerOpService.class);

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_NEEDS_REVIEW = "NEEDS_REVIEW";
    public static final String STATUS_CLOSED = "CLOSED";
    public static final String OP_CAPTURE = "CAPTURE";
    public static final String OP_REFUND = "REFUND";

    private static final String ADMIN_VIEW_COLUMNS =
            """
            id, payment_id, op_type, status, actor, reason, ledger_idempotency_key,
            amount_paise, fee_paise, total_paise, net_to_merchant_paise, fee_payer, currency,
            capture_journal_id, reversal_request_id, ledger_journal_id,
            retry_count, max_attempts, next_attempt_at, last_error,
            closed_at, closed_by, close_reason, created_at, updated_at
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final PaymentRepository paymentRepository;
    private final PaymentStateMachine paymentStateMachine;
    private final LedgerAccountManager ledgerAccountManager;
    private final LedgerClient ledgerClient;
    private final IdempotencyHelper idempotencyHelper;
    private final AdminAuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final int defaultMaxAttempts;
    private final long backoffBaseMs;
    private final long backoffMaxMs;
    private final long leaseMs;
    private final Clock clock = Clock.systemUTC();

    public LedgerOpService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            PaymentRepository paymentRepository,
            PaymentStateMachine paymentStateMachine,
            LedgerAccountManager ledgerAccountManager,
            LedgerClient ledgerClient,
            IdempotencyHelper idempotencyHelper,
            AdminAuditLogService auditLogService,
            ObjectMapper objectMapper,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.paymentRepository = paymentRepository;
        this.paymentStateMachine = paymentStateMachine;
        this.ledgerAccountManager = ledgerAccountManager;
        this.ledgerClient = ledgerClient;
        this.idempotencyHelper = idempotencyHelper;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        PaymentsProperties.LedgerOpsProps cfg = properties.getLedgerOps();
        this.defaultMaxAttempts = Math.max(1, cfg.getMaxAttempts());
        this.backoffBaseMs = Math.max(10L, cfg.getBackoffBaseMs());
        this.backoffMaxMs = Math.max(this.backoffBaseMs, cfg.getBackoffMaxMs());
        this.leaseMs = Math.max(100L, cfg.getLeaseMs());
    }

    /**
     * Enqueues a {@code PENDING CAPTURE} op for auto-capture inside the caller's active transaction
     * (never invokes HTTP). Idempotent if a blocking op already exists for {@code paymentId}.
     */
    public void enqueueAutoCaptureInCurrentTx(PaymentEntity payment, Instant now) {
        UUID paymentId = payment.getId();
        Integer existing = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_ops WHERE payment_id = ? AND status IN ('PENDING', 'NEEDS_REVIEW')",
                Integer.class, paymentId
        );
        if (existing != null && existing > 0) {
            return;
        }
        FeeCalculator.FeeBreakdown breakdown =
                FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());
        jdbcTemplate.update(
                """
                INSERT INTO ledger_ops (
                    id, payment_id, idempotency_key_row_id, op_type, status, actor, reason,
                    ledger_idempotency_key, amount_paise, fee_paise, total_paise, net_to_merchant_paise,
                    fee_payer, currency, retry_count, max_attempts, next_attempt_at, created_at, updated_at
                )
                VALUES (?, ?, NULL, 'CAPTURE', 'PENDING', 'system:auto-capture', 'Checkout payment auto-captured',
                        ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """,
                UUID.randomUUID(), paymentId, "capture:" + paymentId,
                breakdown.amountPaise(), breakdown.feePaise(), breakdown.totalPaise(), breakdown.netToMerchantPaise(),
                breakdown.feePayer(), payment.getCurrency().trim(),
                defaultMaxAttempts, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
        );
    }

    /**
     * Executes a leased {@code ledger_ops} row strictly outside any database transaction during
     * LedgerGuard HTTP calls, using only the immutable values saved on {@code op}.
     * Returns the serialized HTTP response JSON (for synchronous API callers) or {@code null}
     * if fenced out by a newer lease owner.
     */
    public String executeLeasedOp(LedgerOpRow op, String leaseOwner, UUID callerIdemKeyRowId) {
        UUID targetIdemKeyRowId = callerIdemKeyRowId != null ? callerIdemKeyRowId : op.idempotencyKeyRowId();
        try {
            if (OP_CAPTURE.equals(op.opType())) {
                return executeCaptureOp(op, leaseOwner, targetIdemKeyRowId);
            }
            return executeRefundOp(op, leaseOwner, targetIdemKeyRowId);
        } catch (LedgerClient.LedgerCallException ex) {
            handleLedgerCallFailure(op, leaseOwner, targetIdemKeyRowId, ex);
            throw ex;
        } catch (RuntimeException ex) {
            // Count any non-ledger-call failure (e.g., final DB write, account creation, or response
            // parsing failure), apply backoff, and move to NEEDS_REVIEW at max_attempts — never
            // FAILED. If the DB itself is unavailable while recording this, leave the lease so
            // lease expiry recovers the operation.
            handleNonLedgerFailure(op, leaseOwner, ex);
            throw ex;
        }
    }

    private String executeCaptureOp(LedgerOpRow op, String leaseOwner, UUID targetIdemKeyRowId) {
        UUID clearingId = op.clearingAccountId();
        UUID merchantAcctId = op.merchantAccountId();
        UUID feesId = op.feesAccountId();

        // Resolve account IDs outside any DB TX and persist them ONCE onto ledger_ops before posting.
        if (clearingId == null || merchantAcctId == null || feesId == null) {
            UUID merchantId = jdbcTemplate.queryForObject(
                    "SELECT merchant_id FROM payments WHERE id = ?", UUID.class, op.paymentId());
            LedgerAccountManager.GlobalAccounts globals = ledgerAccountManager.getOrEnsureGlobalAccounts();
            UUID resolvedMerchantAcct = ledgerAccountManager.ensureMerchantAccount(merchantId);
            clearingId = clearingId != null ? clearingId : globals.clearingAccountId();
            feesId = feesId != null ? feesId : globals.feesAccountId();
            merchantAcctId = merchantAcctId != null ? merchantAcctId : resolvedMerchantAcct;
            saveAccountIdsIfUnset(op.id(), leaseOwner, clearingId, merchantAcctId, feesId);
        }

        // Post journal strictly outside any DB TX using exact saved snapshot values.
        UUID captureJournalId = ledgerClient.postCaptureJournal(
                op.ledgerIdempotencyKey(),
                clearingId,
                merchantAcctId,
                feesId,
                op.totalPaise(),
                op.feePaise(),
                op.currency(),
                "Rayspay capture " + op.paymentId()
        );

        // Short fenced TX 2: finalize payment, checkout session, outbox event, ledger_ops, idempotency row.
        return transactionTemplate.execute(status -> {
            PaymentEntity payment = paymentRepository.findByIdForUpdate(op.paymentId()).orElse(null);
            if (payment == null) {
                return null;
            }
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            int owned = jdbcTemplate.update(
                    """
                    UPDATE ledger_ops
                    SET status = 'COMPLETED', ledger_journal_id = ?, last_error = NULL,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    captureJournalId, Timestamp.from(now), op.id(), leaseOwner
            );
            if (owned != 1) {
                log.warn("Ledger capture finalization fenced stale lease opId={} paymentId={}",
                        op.id(), op.paymentId());
                return null;
            }

            if (payment.getStatus() == PaymentStatus.AUTHORIZED) {
                payment.setLedgerCaptureJournalId(captureJournalId);
                paymentStateMachine.transition(payment, PaymentStatus.CAPTURED, op.actor(), op.reason());

                jdbcTemplate.update(
                        """
                        UPDATE checkout_sessions
                        SET status = 'completed', updated_at = ?
                        WHERE payment_id = ? AND status = 'open'
                        """,
                        Timestamp.from(payment.getUpdatedAt()),
                        op.paymentId()
                );

                UUID eventId = UUID.randomUUID();
                Map<String, Object> outboxPayload = new LinkedHashMap<>();
                outboxPayload.put("eventId", eventId);
                outboxPayload.put("paymentId", op.paymentId());
                outboxPayload.put("merchantId", payment.getMerchantId());
                outboxPayload.put("amountPaise", op.amountPaise());
                outboxPayload.put("feePaise", op.feePaise());
                outboxPayload.put("netPaise", op.netToMerchantPaise());
                outboxPayload.put("totalPaise", op.totalPaise());
                outboxPayload.put("netToMerchantPaise", op.netToMerchantPaise());
                outboxPayload.put("feePayer", op.feePayer());
                outboxPayload.put("currency", op.currency());
                outboxPayload.put("status", PaymentStatus.CAPTURED.dbValue());
                outboxPayload.put("ledgerCaptureJournalId", captureJournalId);
                outboxPayload.put("occurredAt", payment.getUpdatedAt());
                outboxPayload.put("createdAt", payment.getUpdatedAt());
                insertOutboxEvent(eventId, op.paymentId(), "payment.captured", outboxPayload, payment.getUpdatedAt());
            }

            CaptureResponse response = new CaptureResponse(
                    op.paymentId(),
                    PaymentStatus.CAPTURED.dbValue(),
                    op.amountPaise(),
                    op.feePaise(),
                    op.netToMerchantPaise(),
                    op.currency(),
                    payment.getMerchantReference(),
                    captureJournalId,
                    payment.getUpdatedAt(),
                    op.totalPaise(),
                    op.netToMerchantPaise(),
                    op.feePayer()
            );
            String json = objectMapper.writeValueAsString(response);
            storeIdempotencyIfPresent(targetIdemKeyRowId, HttpStatus.OK.value(), json);
            return json;
        });
    }

    private String executeRefundOp(LedgerOpRow op, String leaseOwner, UUID targetIdemKeyRowId) {
        UUID captureJournalId = op.captureJournalId();
        UUID refundJournalId = ledgerClient.reverseJournal(
                captureJournalId,
                op.ledgerIdempotencyKey(),
                op.reason(),
                op.reversalRequestId(),
                reqId -> checkpointReversalRequestId(op.id(), leaseOwner, reqId)
        );

        // Short fenced TX 2: finalize payment, outbox event, ledger_ops, idempotency row.
        return transactionTemplate.execute(status -> {
            PaymentEntity payment = paymentRepository.findByIdForUpdate(op.paymentId()).orElse(null);
            if (payment == null) {
                return null;
            }
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            int owned = jdbcTemplate.update(
                    """
                    UPDATE ledger_ops
                    SET status = 'COMPLETED', ledger_journal_id = ?, last_error = NULL,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    refundJournalId, Timestamp.from(now), op.id(), leaseOwner
            );
            if (owned != 1) {
                log.warn("Ledger refund finalization fenced stale lease opId={} paymentId={}",
                        op.id(), op.paymentId());
                return null;
            }

            if (payment.getStatus() == PaymentStatus.CAPTURED) {
                payment.setLedgerRefundJournalId(refundJournalId);
                paymentStateMachine.transition(payment, PaymentStatus.REFUNDED, op.actor(), op.reason());

                UUID eventId = UUID.randomUUID();
                Map<String, Object> outboxPayload = new LinkedHashMap<>();
                outboxPayload.put("eventId", eventId);
                outboxPayload.put("paymentId", op.paymentId());
                outboxPayload.put("merchantId", payment.getMerchantId());
                outboxPayload.put("amountPaise", op.amountPaise());
                outboxPayload.put("feePaise", op.feePaise());
                outboxPayload.put("totalPaise", op.totalPaise());
                outboxPayload.put("netToMerchantPaise", op.netToMerchantPaise());
                outboxPayload.put("feePayer", op.feePayer());
                outboxPayload.put("currency", op.currency());
                outboxPayload.put("status", PaymentStatus.REFUNDED.dbValue());
                outboxPayload.put("ledgerCaptureJournalId", captureJournalId);
                outboxPayload.put("ledgerRefundJournalId", refundJournalId);
                outboxPayload.put("occurredAt", payment.getUpdatedAt());
                outboxPayload.put("createdAt", payment.getUpdatedAt());
                insertOutboxEvent(eventId, op.paymentId(), "payment.refunded", outboxPayload, payment.getUpdatedAt());
            }

            RefundResponse response = new RefundResponse(
                    op.paymentId(),
                    PaymentStatus.REFUNDED.dbValue(),
                    op.amountPaise(),
                    op.currency(),
                    payment.getMerchantReference(),
                    captureJournalId,
                    refundJournalId,
                    payment.getUpdatedAt(),
                    op.totalPaise(),
                    op.feePaise(),
                    op.netToMerchantPaise(),
                    op.feePayer()
            );
            String json = objectMapper.writeValueAsString(response);
            storeIdempotencyIfPresent(targetIdemKeyRowId, HttpStatus.CREATED.value(), json);
            return json;
        });
    }

    private void handleLedgerCallFailure(
            LedgerOpRow op,
            String leaseOwner,
            UUID targetIdemKeyRowId,
            LedgerClient.LedgerCallException ex) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        int nextCount = op.retryCount() + 1;
        String err = truncate(ex.getDetailCode());

        if (ex.isNeedsReview()) {
            markNeedsReviewIfOwned(op, leaseOwner, nextCount, err, now);
            return;
        }

        if (ex.isRetryable()) {
            if (nextCount >= op.maxAttempts()) {
                // Unknown outcome after max attempts MUST become NEEDS_REVIEW — never FAILED.
                markNeedsReviewIfOwned(op, leaseOwner, nextCount, err, now);
            } else {
                long delayMs = ex.getRetryAfterMs() != null
                        ? ex.getRetryAfterMs()
                        : OutboxRelay.computeBackoffWithJitterMs(nextCount, backoffBaseMs, backoffMaxMs,
                        ThreadLocalRandom.current().nextDouble());
                Instant nextAttempt = now.plusMillis(Math.max(0L, delayMs));
                transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                        """
                        UPDATE ledger_ops
                        SET retry_count = ?, next_attempt_at = ?, last_error = ?,
                            locked_by = NULL, locked_until = NULL, updated_at = ?
                        WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                        """,
                        nextCount, Timestamp.from(nextAttempt), err, Timestamp.from(now), op.id(), leaseOwner
                ));
            }
            return;
        }

        // Permanent 4xx before any journal or reversal request exists: check DB in case step 1 checkpointed.
        transactionTemplate.executeWithoutResult(status -> {
            List<UUID> revReq = jdbcTemplate.query(
                    "SELECT reversal_request_id FROM ledger_ops WHERE id = ?",
                    (rs, rowNum) -> rs.getObject("reversal_request_id", UUID.class),
                    op.id()
            );
            boolean hasReversalReq = !revReq.isEmpty() && revReq.getFirst() != null;
            if (hasReversalReq) {
                jdbcTemplate.update(
                        """
                        UPDATE ledger_ops
                        SET status = 'NEEDS_REVIEW', retry_count = ?, last_error = ?,
                            locked_by = NULL, locked_until = NULL, updated_at = ?
                        WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                        """,
                        nextCount, err, Timestamp.from(now), op.id(), leaseOwner
                );
                log.warn("Ledger op moved to NEEDS_REVIEW opId={} paymentId={} opType={} attempts={} reason={}",
                        op.id(), op.paymentId(), op.opType(), nextCount, err);
            } else {
                jdbcTemplate.update(
                        """
                        UPDATE ledger_ops
                        SET status = 'FAILED', retry_count = ?, last_error = ?,
                            locked_by = NULL, locked_until = NULL, updated_at = ?
                        WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                        """,
                        nextCount, err, Timestamp.from(now), op.id(), leaseOwner
                );
                if (targetIdemKeyRowId != null) {
                    jdbcTemplate.update(
                            "DELETE FROM idempotency_keys WHERE id = ? AND response_status IS NULL",
                            targetIdemKeyRowId
                    );
                }
            }
        });
    }

    private void markNeedsReviewIfOwned(LedgerOpRow op, String leaseOwner, int nextCount, String err, Instant now) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE ledger_ops
                SET status = 'NEEDS_REVIEW', retry_count = ?, last_error = ?,
                    locked_by = NULL, locked_until = NULL, updated_at = ?
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                nextCount, err, Timestamp.from(now), op.id(), leaseOwner
        ));
        if (updated != null && updated == 1) {
            log.warn("Ledger op moved to NEEDS_REVIEW opId={} paymentId={} opType={} attempts={} reason={}",
                    op.id(), op.paymentId(), op.opType(), nextCount, err);
        }
    }

    private void saveAccountIdsIfUnset(
            UUID opId, String leaseOwner, UUID clearingId, UUID merchantAcctId, UUID feesId) {
        transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                """
                UPDATE ledger_ops
                SET clearing_account_id = COALESCE(clearing_account_id, ?),
                    merchant_account_id = COALESCE(merchant_account_id, ?),
                    fees_account_id = COALESCE(fees_account_id, ?),
                    updated_at = ?
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                clearingId, merchantAcctId, feesId,
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                opId, leaseOwner
        ));
    }

    void checkpointReversalRequestId(UUID opId, String leaseOwner, UUID reversalRequestId) {
        transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                """
                UPDATE ledger_ops
                SET reversal_request_id = COALESCE(reversal_request_id, ?), updated_at = ?
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                reversalRequestId,
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                opId, leaseOwner
        ));
    }

    private void handleNonLedgerFailure(LedgerOpRow op, String leaseOwner, RuntimeException ex) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        int nextCount = op.retryCount() + 1;
        String err = truncate("unexpected_" + ex.getClass().getSimpleName());

        try {
            if (nextCount >= op.maxAttempts()) {
                // Unknown outcome after max attempts MUST become NEEDS_REVIEW — never FAILED.
                markNeedsReviewIfOwned(op, leaseOwner, nextCount, err, now);
                return;
            }
            long delayMs = OutboxRelay.computeBackoffWithJitterMs(
                    nextCount, backoffBaseMs, backoffMaxMs, ThreadLocalRandom.current().nextDouble());
            Instant nextAttempt = now.plusMillis(Math.max(0L, delayMs));
            Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                    """
                    UPDATE ledger_ops
                    SET retry_count = ?, next_attempt_at = ?, last_error = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    nextCount, Timestamp.from(nextAttempt), err, Timestamp.from(now), op.id(), leaseOwner
            ));
            if (updated != null && updated == 1) {
                log.warn("Ledger op non-ledger failure scheduled for retry opId={} paymentId={} opType={} attempts={} nextAttemptAt={} reason={}",
                        op.id(), op.paymentId(), op.opType(), nextCount, nextAttempt, err);
            }
        } catch (RuntimeException dbEx) {
            // Database itself may be unavailable; do not mask the original exception and let lease expiry recover.
            log.warn("Failed to record non-ledger op failure; lease expiry will recover opId={} type={}",
                    op.id(), dbEx.getClass().getSimpleName());
        }
    }

    private void storeIdempotencyIfPresent(UUID idemKeyRowId, int httpStatus, String json) {
        if (idemKeyRowId == null) {
            return;
        }
        jdbcTemplate.update(
                """
                UPDATE idempotency_keys
                SET response_status = ?, response_body = ?::jsonb, in_progress_until = NULL
                WHERE id = ? AND response_status IS NULL
                """,
                httpStatus, json, idemKeyRowId
        );
    }

    private void insertOutboxEvent(
            UUID eventId, UUID paymentId, String eventType, Map<String, Object> outboxPayload, Instant now) {
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, next_attempt_at, created_at)
                VALUES (?, 'PAYMENT', ?, ?, ?::jsonb, 'PENDING', 0, ?, ?)
                """,
                eventId, paymentId, eventType, objectMapper.writeValueAsString(outboxPayload),
                Timestamp.from(now), Timestamp.from(now)
        );
    }

    public List<AdminLedgerOpView> listOps(String statusFilter, int limit) {
        int clamped = Math.min(Math.max(limit, 1), 200);
        String effectiveStatus = (statusFilter == null || statusFilter.isBlank()) ? STATUS_NEEDS_REVIEW : statusFilter.trim().toUpperCase();
        return jdbcTemplate.query(
                "SELECT " + ADMIN_VIEW_COLUMNS + " FROM ledger_ops WHERE status = ? ORDER BY created_at DESC, id DESC LIMIT ?",
                LedgerOpService::mapAdminView,
                effectiveStatus, clamped
        );
    }

    public AdminLedgerOpView retryNeedsReviewOp(UUID opId) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        return transactionTemplate.execute(status -> {
            List<String> rows = jdbcTemplate.query(
                    "SELECT status FROM ledger_ops WHERE id = ? FOR UPDATE",
                    (rs, rowNum) -> rs.getString("status"),
                    opId
            );
            if (rows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Ledger operation not found");
            }
            if (!STATUS_NEEDS_REVIEW.equals(rows.getFirst())) {
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_LEDGER_OP_STATE",
                        "Only NEEDS_REVIEW ledger operations can be retried");
            }
            jdbcTemplate.update(
                    """
                    UPDATE ledger_ops
                    SET status = 'PENDING', retry_count = 0, next_attempt_at = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ?
                    """,
                    Timestamp.from(now), Timestamp.from(now), opId
            );
            return jdbcTemplate.queryForObject(
                    "SELECT " + ADMIN_VIEW_COLUMNS + " FROM ledger_ops WHERE id = ?",
                    LedgerOpService::mapAdminView,
                    opId
            );
        });
    }

    /**
     * Atomically transitions a {@code NEEDS_REVIEW} ledger op to {@code CLOSED} (unblocking the
     * payment) and records a {@code ledger_op.closed} entry in {@code admin_audit_log}.
     * Does not call LedgerGuard and does not mutate {@code payments.status}.
     */
    public AdminLedgerOpView closeNeedsReviewOp(UUID opId, String rawReason, String actor) {
        String trimmedReason = rawReason == null ? "" : rawReason.trim();
        if (trimmedReason.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A non-blank reason is required to close a NEEDS_REVIEW ledger operation");
        }
        if (trimmedReason.length() > 500) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Close reason must be at most 500 characters");
        }
        String effectiveActor = (actor == null || actor.isBlank()) ? "admin" : actor.trim();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);

        return transactionTemplate.execute(status -> {
            List<AdminLedgerOpView> rows = jdbcTemplate.query(
                    "SELECT " + ADMIN_VIEW_COLUMNS + " FROM ledger_ops WHERE id = ? FOR UPDATE",
                    LedgerOpService::mapAdminView,
                    opId
            );
            if (rows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Ledger operation not found");
            }
            AdminLedgerOpView existing = rows.getFirst();
            if (!STATUS_NEEDS_REVIEW.equals(existing.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_LEDGER_OP_STATE",
                        "Only NEEDS_REVIEW ledger operations can be closed");
            }
            jdbcTemplate.update(
                    """
                    UPDATE ledger_ops
                    SET status = 'CLOSED', closed_at = ?, closed_by = ?, close_reason = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ?
                    """,
                    Timestamp.from(now), effectiveActor, trimmedReason, Timestamp.from(now), opId
            );
            Map<String, Object> auditDetails = new LinkedHashMap<>();
            auditDetails.put("paymentId", existing.paymentId().toString());
            auditDetails.put("opType", existing.opType());
            auditDetails.put("ledgerIdempotencyKey", existing.ledgerIdempotencyKey());
            auditDetails.put("closeReason", trimmedReason);
            if (existing.reversalRequestId() != null) {
                auditDetails.put("reversalRequestId", existing.reversalRequestId().toString());
            }
            if (existing.lastError() != null) {
                auditDetails.put("lastError", existing.lastError());
            }
            auditLogService.record(
                    effectiveActor,
                    "ledger_op.closed",
                    "ledger_op",
                    opId.toString(),
                    auditDetails
            );
            return jdbcTemplate.queryForObject(
                    "SELECT " + ADMIN_VIEW_COLUMNS + " FROM ledger_ops WHERE id = ?",
                    LedgerOpService::mapAdminView,
                    opId
            );
        });
    }

    private static AdminLedgerOpView mapAdminView(ResultSet rs, int rowNum) throws SQLException {
        Timestamp closedAt = rs.getTimestamp("closed_at");
        return new AdminLedgerOpView(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getString("op_type"),
                rs.getString("status"),
                rs.getString("actor"),
                rs.getString("reason"),
                rs.getString("ledger_idempotency_key"),
                rs.getLong("amount_paise"),
                rs.getLong("fee_paise"),
                rs.getLong("total_paise"),
                rs.getLong("net_to_merchant_paise"),
                rs.getString("fee_payer"),
                rs.getString("currency").trim(),
                rs.getObject("capture_journal_id", UUID.class),
                rs.getObject("reversal_request_id", UUID.class),
                rs.getObject("ledger_journal_id", UUID.class),
                rs.getInt("retry_count"),
                rs.getInt("max_attempts"),
                rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("last_error"),
                closedAt == null ? null : closedAt.toInstant(),
                rs.getString("closed_by"),
                rs.getString("close_reason"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    public String buildStoredResponseJson(LedgerOpRow op, PaymentEntity payment) {
        if (OP_CAPTURE.equals(op.opType())) {
            return objectMapper.writeValueAsString(new CaptureResponse(
                    op.paymentId(),
                    PaymentStatus.CAPTURED.dbValue(),
                    op.amountPaise(),
                    op.feePaise(),
                    op.netToMerchantPaise(),
                    op.currency(),
                    payment.getMerchantReference(),
                    op.ledgerJournalId(),
                    payment.getUpdatedAt(),
                    op.totalPaise(),
                    op.netToMerchantPaise(),
                    op.feePayer()
            ));
        }
        return objectMapper.writeValueAsString(new RefundResponse(
                op.paymentId(),
                PaymentStatus.REFUNDED.dbValue(),
                op.amountPaise(),
                op.currency(),
                payment.getMerchantReference(),
                op.captureJournalId(),
                op.ledgerJournalId(),
                payment.getUpdatedAt(),
                op.totalPaise(),
                op.feePaise(),
                op.netToMerchantPaise(),
                op.feePayer()
        ));
    }

    public static LedgerOpRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp lu = rs.getTimestamp("locked_until");
        return new LedgerOpRow(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("idempotency_key_row_id", UUID.class),
                rs.getString("op_type"),
                rs.getString("status"),
                rs.getString("actor"),
                rs.getString("reason"),
                rs.getString("ledger_idempotency_key"),
                rs.getLong("amount_paise"),
                rs.getLong("fee_paise"),
                rs.getLong("total_paise"),
                rs.getLong("net_to_merchant_paise"),
                rs.getString("fee_payer"),
                rs.getString("currency").trim(),
                rs.getObject("clearing_account_id", UUID.class),
                rs.getObject("merchant_account_id", UUID.class),
                rs.getObject("fees_account_id", UUID.class),
                rs.getObject("capture_journal_id", UUID.class),
                rs.getObject("reversal_request_id", UUID.class),
                rs.getObject("ledger_journal_id", UUID.class),
                rs.getInt("retry_count"),
                rs.getInt("max_attempts"),
                lu == null ? null : lu.toInstant()
        );
    }

    public long getLeaseMs() {
        return leaseMs;
    }

    public int getDefaultMaxAttempts() {
        return defaultMaxAttempts;
    }

    private static String truncate(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ledger_error";
        }
        return raw.length() > 255 ? raw.substring(0, 255) : raw;
    }

    public record LedgerOpRow(
            UUID id,
            UUID paymentId,
            UUID idempotencyKeyRowId,
            String opType,
            String status,
            String actor,
            String reason,
            String ledgerIdempotencyKey,
            long amountPaise,
            long feePaise,
            long totalPaise,
            long netToMerchantPaise,
            String feePayer,
            String currency,
            UUID clearingAccountId,
            UUID merchantAccountId,
            UUID feesAccountId,
            UUID captureJournalId,
            UUID reversalRequestId,
            UUID ledgerJournalId,
            int retryCount,
            int maxAttempts,
            Instant lockedUntil
    ) {
    }

    public record AdminLedgerOpView(
            UUID id,
            UUID paymentId,
            String opType,
            String status,
            String actor,
            String reason,
            String ledgerIdempotencyKey,
            long amountPaise,
            long feePaise,
            long totalPaise,
            long netToMerchantPaise,
            String feePayer,
            String currency,
            UUID captureJournalId,
            UUID reversalRequestId,
            UUID ledgerJournalId,
            int retryCount,
            int maxAttempts,
            Instant nextAttemptAt,
            String lastError,
            Instant closedAt,
            String closedBy,
            String closeReason,
            Instant createdAt,
            Instant updatedAt
    ) {
    }
}
