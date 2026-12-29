package com.rays.payments.ledger;

import com.rays.payments.common.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Lease-based background worker for pending {@code ledger_ops} rows (auto-capture, crashed
 * capture/refund recovery, and retries after {@code 429}/{@code 408}/{@code 5xx}/timeouts).
 * Renews leases for remaining unstarted items in the batch before each item so slow batches
 * cannot outlive their lease.
 */
@Service
public class LedgerOpWorker {

    private static final Logger log = LoggerFactory.getLogger(LedgerOpWorker.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final LedgerOpService ledgerOpService;
    private final int batchSize;
    private final long leaseMs;
    private final Clock clock = Clock.systemUTC();

    public LedgerOpWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            LedgerOpService ledgerOpService,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.ledgerOpService = ledgerOpService;
        PaymentsProperties.LedgerOpsProps cfg = properties.getLedgerOps();
        this.batchSize = Math.max(1, cfg.getBatchSize());
        this.leaseMs = Math.max(100L, cfg.getLeaseMs());
    }

    public WorkerStats processPendingOnce() {
        String leaseOwner = "ledger-worker-" + UUID.randomUUID();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plusMillis(leaseMs);

        List<LedgerOpService.LedgerOpRow> claimed = transactionTemplate.execute(status -> jdbcTemplate.query(
                """
                WITH candidates AS (
                    SELECT id
                    FROM ledger_ops
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= ?
                      AND (locked_until IS NULL OR locked_until <= ?)
                    ORDER BY next_attempt_at ASC, created_at ASC, id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE ledger_ops o
                SET locked_by = ?, locked_until = ?, updated_at = ?
                FROM candidates c
                WHERE o.id = c.id
                RETURNING o.id, o.payment_id, o.idempotency_key_row_id, o.op_type, o.status, o.actor, o.reason,
                          o.ledger_idempotency_key, o.amount_paise, o.fee_paise, o.total_paise,
                          o.net_to_merchant_paise, o.fee_payer, o.currency, o.clearing_account_id,
                          o.merchant_account_id, o.fees_account_id, o.capture_journal_id,
                          o.reversal_request_id, o.ledger_journal_id, o.retry_count, o.max_attempts,
                          o.locked_until
                """,
                LedgerOpService::mapRow,
                Timestamp.from(now),
                Timestamp.from(now),
                batchSize,
                leaseOwner,
                Timestamp.from(leaseUntil),
                Timestamp.from(now)
        ));

        if (claimed == null || claimed.isEmpty()) {
            return new WorkerStats(0, 0, 0, 0);
        }

        int completed = 0;
        int failed = 0;
        int staleFenced = 0;

        for (int i = 0; i < claimed.size(); i++) {
            LedgerOpService.LedgerOpRow op = claimed.get(i);
            List<UUID> remainingIds = claimed.subList(i, claimed.size()).stream()
                    .map(LedgerOpService.LedgerOpRow::id).toList();
            if (!renewBatchLease(op.id(), remainingIds, leaseOwner)) {
                staleFenced++;
                continue;
            }
            try {
                String res = ledgerOpService.executeLeasedOp(op, leaseOwner, null);
                if (res != null) {
                    completed++;
                } else {
                    staleFenced++;
                }
            } catch (LedgerClient.LedgerCallException ex) {
                failed++;
            } catch (RuntimeException ex) {
                log.warn("Ledger op worker unexpected failure opId={} type={}", op.id(), ex.getClass().getSimpleName());
                failed++;
            }
        }

        if (staleFenced > 0) {
            log.warn("Ledger op worker fenced stale lease updates count={}", staleFenced);
        }
        WorkerStats stats = new WorkerStats(claimed.size(), completed, failed, staleFenced);
        log.info("Ledger op worker batch claimed={} completed={} failed={} fenced={}",
                stats.claimed(), stats.completed(), stats.failed(), stats.fenced());
        return stats;
    }

    boolean renewBatchLease(UUID currentId, List<UUID> remainingIds, String leaseOwner) {
        if (remainingIds.isEmpty()) {
            return false;
        }
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant renewedUntil = now.plusMillis(leaseMs);
        String placeholders = remainingIds.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(Timestamp.from(renewedUntil));
        params.add(Timestamp.from(now));
        params.add(leaseOwner);
        params.add(Timestamp.from(now));
        params.addAll(remainingIds);
        List<UUID> renewed = transactionTemplate.execute(status -> jdbcTemplate.query(
                "UPDATE ledger_ops SET locked_until = ?, updated_at = ? "
                        + "WHERE status = 'PENDING' AND locked_by = ? AND locked_until > ? AND id IN (" + placeholders + ") "
                        + "RETURNING id",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                params.toArray()
        ));
        return renewed != null && renewed.contains(currentId);
    }

    public record WorkerStats(int claimed, int completed, int failed, int fenced) {
    }
}
