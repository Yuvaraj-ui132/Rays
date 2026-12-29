package com.rays.payments.webhook;

import com.rays.payments.common.ApiException;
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
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * Reconciles durable {@code webhook_sync_ops} rows whose lease expired (for example after a crash
 * between calling Hookmend and committing Postgres, or a transient Hookmend outage during delete).
 * Runs all Hookmend HTTP calls strictly outside any database transaction and enforces monotonic
 * {@code sync_version} ordering per merchant so stale ops never overwrite newer registrations or deletes.
 */
@Service
public class WebhookSyncReconciler {

    private static final Logger log = LoggerFactory.getLogger(WebhookSyncReconciler.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final HookmendClient hookmendClient;
    private final WebhookEndpointService webhookEndpointService;
    private final int batchSize;
    private final int maxAttempts;
    private final long backoffBaseMs;
    private final long backoffMaxMs;
    private final long leaseMs;
    private final Clock clock = Clock.systemUTC();

    public WebhookSyncReconciler(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            HookmendClient hookmendClient,
            WebhookEndpointService webhookEndpointService,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.hookmendClient = hookmendClient;
        this.webhookEndpointService = webhookEndpointService;
        PaymentsProperties.WebhookSyncProps cfg = properties.getWebhookSync();
        this.batchSize = Math.max(1, cfg.getBatchSize());
        this.maxAttempts = Math.max(1, cfg.getMaxAttempts());
        this.backoffBaseMs = Math.max(10L, cfg.getBackoffBaseMs());
        this.backoffMaxMs = Math.max(this.backoffBaseMs, cfg.getBackoffMaxMs());
        this.leaseMs = Math.max(100L, cfg.getLeaseMs());
    }

    public ReconcileStats reconcileOnce() {
        String leaseOwner = "wh-sync-" + UUID.randomUUID();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plusMillis(leaseMs);

        List<SyncOpRow> ops = transactionTemplate.execute(status -> jdbcTemplate.query(
                """
                WITH candidates AS (
                    SELECT id
                    FROM webhook_sync_ops
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= ?
                      AND (locked_until IS NULL OR locked_until <= ?)
                    ORDER BY sync_version ASC, created_at ASC, id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE webhook_sync_ops w
                SET locked_by = ?, locked_until = ?, updated_at = ?
                FROM candidates c
                WHERE w.id = c.id
                RETURNING w.id, w.merchant_id, w.op_type, w.target_endpoint_id, w.url,
                          w.hookmend_source_id, w.hookmend_slug, w.sync_version, w.retry_count
                """,
                (rs, rowNum) -> new SyncOpRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("op_type"),
                        rs.getObject("target_endpoint_id", UUID.class),
                        rs.getString("url"),
                        rs.getString("hookmend_source_id"),
                        rs.getString("hookmend_slug"),
                        rs.getLong("sync_version"),
                        rs.getInt("retry_count")
                ),
                Timestamp.from(now),
                Timestamp.from(now),
                batchSize,
                leaseOwner,
                Timestamp.from(leaseUntil),
                Timestamp.from(now)
        ));

        if (ops == null || ops.isEmpty()) {
            return new ReconcileStats(0, 0, 0, 0);
        }

        int completed = 0;
        int retried = 0;
        int failed = 0;
        int staleFenced = 0;
        List<SchemaTask> schemaTasks = new ArrayList<>();

        for (int i = 0; i < ops.size(); i++) {
            SyncOpRow op = ops.get(i);
            List<UUID> remainingIds = ops.subList(i, ops.size()).stream().map(SyncOpRow::id).toList();
            if (!renewBatchLease(op.id(), remainingIds, leaseOwner)) {
                staleFenced++;
                continue;
            }
            try {
                if ("UPSERT".equals(op.opType())) {
                    HookmendClient.HookmendSource source =
                            hookmendClient.upsertMerchantSource(op.merchantId(), op.url());
                    UUID appliedEndpointId = webhookEndpointService.completeUpsertOp(op.id(), leaseOwner, op.merchantId(),
                            op.syncVersion(), op.url(), source);
                    if (appliedEndpointId != null) {
                        // Defer schema provisioning until after the leased op loop so slow schema calls
                        // cannot expire leases on remaining unstarted ops in the batch.
                        schemaTasks.add(new SchemaTask(appliedEndpointId, source.id()));
                    }
                } else {
                    hookmendClient.deactivateSource(op.hookmendSourceId());
                    webhookEndpointService.completeDeleteOp(op.id(), leaseOwner, op.merchantId(), op.syncVersion());
                }
                completed++;
            } catch (ApiException ex) {
                int nextCount = op.retryCount() + 1;
                if (nextCount >= maxAttempts) {
                    markFailedIfOwned(op.id(), leaseOwner, nextCount, ex.getCode());
                    failed++;
                } else {
                    long delayMs = OutboxRelay.computeBackoffWithJitterMs(nextCount, backoffBaseMs, backoffMaxMs,
                            ThreadLocalRandom.current().nextDouble());
                    markRetryIfOwned(op.id(), leaseOwner, nextCount, Instant.now(clock).plusMillis(delayMs), ex.getCode());
                    retried++;
                }
            }
        }

        // Provision schemas strictly outside any DB transaction and outside the op lease loop.
        for (SchemaTask task : schemaTasks) {
            webhookEndpointService.provisionAndRecordSchemas(task.endpointId(), task.sourceId());
        }

        if (staleFenced > 0) {
            log.warn("Webhook sync reconcile fenced stale lease updates count={}", staleFenced);
        }
        ReconcileStats stats = new ReconcileStats(ops.size(), completed, retried, failed);
        log.info("Webhook sync reconcile claimed={} completed={} retried={} failed={} fenced={}",
                stats.claimed(), stats.completed(), stats.retried(), stats.failed(), staleFenced);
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
                "UPDATE webhook_sync_ops SET locked_until = ?, updated_at = ? "
                        + "WHERE status = 'PENDING' AND locked_by = ? AND locked_until > ? AND id IN (" + placeholders + ") "
                        + "RETURNING id",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                params.toArray()
        ));
        return renewed != null && renewed.contains(currentId);
    }

    private void markRetryIfOwned(UUID id, String leaseOwner, int retryCount, Instant nextAttempt, String error) {
        transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                """
                UPDATE webhook_sync_ops
                SET retry_count = ?, next_attempt_at = ?, last_error = ?,
                    locked_by = NULL, locked_until = NULL, updated_at = ?
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                retryCount, Timestamp.from(nextAttempt), error,
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                id, leaseOwner
        ));
    }

    private void markFailedIfOwned(UUID id, String leaseOwner, int retryCount, String error) {
        transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                """
                UPDATE webhook_sync_ops
                SET status = 'FAILED', retry_count = ?, last_error = ?,
                    locked_by = NULL, locked_until = NULL, updated_at = ?
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                retryCount, error,
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                id, leaseOwner
        ));
    }

    private record SchemaTask(UUID endpointId, String sourceId) {
    }

    private record SyncOpRow(
            UUID id,
            UUID merchantId,
            String opType,
            UUID targetEndpointId,
            String url,
            String hookmendSourceId,
            String hookmendSlug,
            long syncVersion,
            int retryCount
    ) {
    }

    public record ReconcileStats(int claimed, int completed, int retried, int failed) {
    }
}
