package com.rays.payments.simulator;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.domain.PaymentEntity;
import com.rays.payments.domain.PaymentRepository;
import com.rays.payments.domain.PaymentStateMachine;
import com.rays.payments.domain.PaymentStatus;
import com.rays.payments.ledger.FeeCalculator;
import com.rays.payments.webhook.OutboxRelay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * Durable, lease-based dispatcher for {@code auth_dispatch_requests}.
 * Calls the simulator strictly outside any database transaction, retries transient failures
 * with exponential backoff, and transitions payments still in {@code created} to {@code failed}
 * once max dispatch attempts are exhausted so no payment is stuck in {@code created} forever.
 */
@Service
public class AuthDispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(AuthDispatchWorker.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final PaymentRepository paymentRepository;
    private final PaymentStateMachine paymentStateMachine;
    private final SimulatorClient simulatorClient;
    private final ObjectMapper objectMapper;
    private final int batchSize;
    private final int defaultMaxAttempts;
    private final long backoffBaseMs;
    private final long backoffMaxMs;
    private final long leaseMs;
    private final Clock clock = Clock.systemUTC();

    public AuthDispatchWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            PaymentRepository paymentRepository,
            PaymentStateMachine paymentStateMachine,
            SimulatorClient simulatorClient,
            ObjectMapper objectMapper,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.paymentRepository = paymentRepository;
        this.paymentStateMachine = paymentStateMachine;
        this.simulatorClient = simulatorClient;
        this.objectMapper = objectMapper;
        PaymentsProperties.AuthDispatchProps cfg = properties.getAuthDispatch();
        this.batchSize = Math.max(1, cfg.getBatchSize());
        this.defaultMaxAttempts = Math.max(1, cfg.getMaxAttempts());
        this.backoffBaseMs = Math.max(10L, cfg.getBackoffBaseMs());
        this.backoffMaxMs = Math.max(this.backoffBaseMs, cfg.getBackoffMaxMs());
        this.leaseMs = Math.max(100L, cfg.getLeaseMs());
    }

    public DispatchStats dispatchPendingOnce() {
        String leaseOwner = "auth-worker-" + UUID.randomUUID();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plusMillis(leaseMs);

        List<DispatchRow> claimed = transactionTemplate.execute(status -> jdbcTemplate.query(
                """
                WITH candidates AS (
                    SELECT payment_id
                    FROM auth_dispatch_requests
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= ?
                      AND (locked_until IS NULL OR locked_until <= ?)
                    ORDER BY next_attempt_at ASC, created_at ASC, payment_id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE auth_dispatch_requests d
                SET locked_by = ?, locked_until = ?, updated_at = ?
                FROM candidates c
                WHERE d.payment_id = c.payment_id
                RETURNING d.payment_id, d.merchant_id, d.amount_paise, d.scenario,
                          d.request_id, d.retry_count, d.max_attempts
                """,
                (rs, rowNum) -> new DispatchRow(
                        rs.getObject("payment_id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getLong("amount_paise"),
                        rs.getString("scenario"),
                        rs.getString("request_id"),
                        rs.getInt("retry_count"),
                        rs.getInt("max_attempts")
                ),
                Timestamp.from(now),
                Timestamp.from(now),
                batchSize,
                leaseOwner,
                Timestamp.from(leaseUntil),
                Timestamp.from(now)
        ));

        if (claimed == null || claimed.isEmpty()) {
            return new DispatchStats(0, 0, 0, 0, 0);
        }

        int dispatched = 0;
        int retried = 0;
        int deadLetter = 0;
        int skipped = 0;

        for (int i = 0; i < claimed.size(); i++) {
            DispatchRow row = claimed.get(i);
            List<UUID> remainingIds = claimed.subList(i, claimed.size()).stream()
                    .map(DispatchRow::paymentId).toList();
            if (!renewBatchLease(row.paymentId(), remainingIds, leaseOwner)) {
                continue;
            }

            // Skip simulator call if payment already moved out of 'created'.
            String currentStatus = jdbcTemplate.queryForObject(
                    "SELECT status FROM payments WHERE id = ?", String.class, row.paymentId());
            if (!PaymentStatus.CREATED.dbValue().equals(currentStatus)) {
                markDispatchedIfOwned(row.paymentId(), leaseOwner);
                skipped++;
                continue;
            }

            try {
                simulatorClient.requestAuthorization(
                        row.paymentId(), row.amountPaise(), row.scenario(), row.requestId());
                markDispatchedIfOwned(row.paymentId(), leaseOwner);
                dispatched++;
            } catch (ApiException ex) {
                int nextCount = row.retryCount() + 1;
                if (nextCount >= row.maxAttempts()) {
                    markDeadLetterAndFailPaymentIfOwned(row.paymentId(), leaseOwner, nextCount, ex.getCode());
                    deadLetter++;
                } else {
                    long delayMs = OutboxRelay.computeBackoffWithJitterMs(nextCount, backoffBaseMs, backoffMaxMs,
                            ThreadLocalRandom.current().nextDouble());
                    markRetryIfOwned(row.paymentId(), leaseOwner, nextCount,
                            Instant.now(clock).plusMillis(delayMs), ex.getCode());
                    retried++;
                }
            }
        }

        DispatchStats stats = new DispatchStats(claimed.size(), dispatched, skipped, retried, deadLetter);
        log.info("Auth dispatch batch claimed={} dispatched={} skipped={} retried={} deadLetter={}",
                stats.claimed(), stats.dispatched(), stats.skipped(), stats.retried(), stats.deadLetter());
        return stats;
    }

    boolean renewBatchLease(UUID currentPaymentId, List<UUID> remainingPaymentIds, String leaseOwner) {
        if (remainingPaymentIds.isEmpty()) {
            return false;
        }
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant renewedUntil = now.plusMillis(leaseMs);
        String placeholders = remainingPaymentIds.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(Timestamp.from(renewedUntil));
        params.add(Timestamp.from(now));
        params.add(leaseOwner);
        params.add(Timestamp.from(now));
        params.addAll(remainingPaymentIds);
        List<UUID> renewed = transactionTemplate.execute(status -> jdbcTemplate.query(
                "UPDATE auth_dispatch_requests SET locked_until = ?, updated_at = ? "
                        + "WHERE status = 'PENDING' AND locked_by = ? AND locked_until > ? AND payment_id IN (" + placeholders + ") "
                        + "RETURNING payment_id",
                (rs, rowNum) -> rs.getObject("payment_id", UUID.class),
                params.toArray()
        ));
        return renewed != null && renewed.contains(currentPaymentId);
    }

    public boolean markDispatchedIfOwned(UUID paymentId, String leaseOwner) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE auth_dispatch_requests
                SET status = 'DISPATCHED', last_error = NULL,
                    locked_by = NULL, locked_until = NULL, updated_at = ?
                WHERE payment_id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                paymentId, leaseOwner
        ));
        return updated != null && updated == 1;
    }

    public boolean markRetryIfOwned(UUID paymentId, String leaseOwner, int retryCount, Instant nextAttempt, String error) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE auth_dispatch_requests
                SET retry_count = ?, next_attempt_at = ?, last_error = ?,
                    locked_by = NULL, locked_until = NULL, updated_at = ?
                WHERE payment_id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                retryCount,
                Timestamp.from(nextAttempt),
                truncate(error),
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                paymentId, leaseOwner
        ));
        return updated != null && updated == 1;
    }

    public void markDeadLetterAndFailPaymentIfOwned(UUID paymentId, String leaseOwner, int retryCount, String error) {
        transactionTemplate.executeWithoutResult(status -> {
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            int updated = jdbcTemplate.update(
                    """
                    UPDATE auth_dispatch_requests
                    SET status = 'DEAD_LETTER', retry_count = ?, last_error = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE payment_id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    retryCount, truncate(error), Timestamp.from(now), paymentId, leaseOwner
            );
            if (updated != 1) {
                return;
            }
            PaymentEntity payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
            if (payment == null || payment.getStatus() != PaymentStatus.CREATED) {
                return;
            }
            paymentStateMachine.transition(payment, PaymentStatus.FAILED, "system:auth-dispatch",
                    "authorization_dispatch_exhausted");

            jdbcTemplate.update(
                    """
                    UPDATE checkout_sessions
                    SET status = 'completed', updated_at = ?
                    WHERE payment_id = ? AND status = 'open'
                    """,
                    Timestamp.from(now), paymentId
            );

            FeeCalculator.FeeBreakdown breakdown =
                    FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());
            UUID eventId = UUID.randomUUID();
            Map<String, Object> outboxPayload = new LinkedHashMap<>();
            outboxPayload.put("eventId", eventId);
            outboxPayload.put("paymentId", paymentId);
            outboxPayload.put("merchantId", payment.getMerchantId());
            outboxPayload.put("amountPaise", breakdown.amountPaise());
            outboxPayload.put("feePaise", breakdown.feePaise());
            outboxPayload.put("totalPaise", breakdown.totalPaise());
            outboxPayload.put("netToMerchantPaise", breakdown.netToMerchantPaise());
            outboxPayload.put("feePayer", breakdown.feePayer());
            outboxPayload.put("currency", payment.getCurrency().trim());
            outboxPayload.put("status", PaymentStatus.FAILED.dbValue());
            outboxPayload.put("reason", "authorization_dispatch_exhausted");
            outboxPayload.put("occurredAt", now);
            outboxPayload.put("createdAt", now);
            jdbcTemplate.update(
                    """
                    INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, next_attempt_at, created_at)
                    VALUES (?, 'PAYMENT', ?, 'payment.failed', ?::jsonb, 'PENDING', 0, ?, ?)
                    """,
                    eventId, paymentId, objectMapper.writeValueAsString(outboxPayload),
                    Timestamp.from(now), Timestamp.from(now)
            );
        });
    }

    public long getLeaseMs() {
        return leaseMs;
    }

    public int getDefaultMaxAttempts() {
        return defaultMaxAttempts;
    }

    private static String truncate(String raw) {
        if (raw == null || raw.isBlank()) {
            return "dispatch_failed";
        }
        return raw.length() > 255 ? raw.substring(0, 255) : raw;
    }

    private record DispatchRow(
            UUID paymentId,
            UUID merchantId,
            long amountPaise,
            String scenario,
            String requestId,
            int retryCount,
            int maxAttempts
    ) {
    }

    public record DispatchStats(int claimed, int dispatched, int skipped, int retried, int deadLetter) {
    }
}
