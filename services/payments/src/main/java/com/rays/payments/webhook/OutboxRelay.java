package com.rays.payments.webhook;

import com.rays.payments.common.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * Lease-based outbox relay delivering {@code PENDING} {@code outbox_events} rows to hookmend
 * {@code POST /ingest/m-<merchantId>} with NO database transaction or connection held during
 * outbound HTTP calls.
 *
 * <ol>
 *   <li>Short claim TX: claims due rows with {@code FOR UPDATE SKIP LOCKED}, writes unique
 *       {@code locked_by} + {@code locked_until}, and loads active endpoint slugs.</li>
 *   <li>No TX: calls Hookmend over HTTP using the stable {@code outbox_events.id} delivery ID.</li>
 *   <li>Short record TX: conditionally updates row guarded by {@code status = 'PENDING' AND locked_by = ?}
 *       so an expired old lease owner can never overwrite a newer result.</li>
 * </ol>
 *
 * Logs counts only — never payloads, URLs, or secrets.
 */
@Service
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final HookmendClient hookmendClient;
    private final ObjectMapper objectMapper;
    private final int batchSize;
    private final int maxAttempts;
    private final long backoffBaseMs;
    private final long backoffMaxMs;
    private final long leaseMs;
    private final Clock clock = Clock.systemUTC();

    public OutboxRelay(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            HookmendClient hookmendClient,
            ObjectMapper objectMapper,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.hookmendClient = hookmendClient;
        this.objectMapper = objectMapper;
        PaymentsProperties.OutboxRelayProps cfg = properties.getOutboxRelay();
        this.batchSize = Math.max(1, cfg.getBatchSize());
        this.maxAttempts = Math.max(1, cfg.getMaxAttempts());
        this.backoffBaseMs = Math.max(10L, cfg.getBackoffBaseMs());
        this.backoffMaxMs = Math.max(this.backoffBaseMs, cfg.getBackoffMaxMs());
        this.leaseMs = Math.max(100L, cfg.getLeaseMs());
    }

    public RelayStats relayOnce() {
        String leaseOwner = "relay-" + UUID.randomUUID();
        Instant claimNow = Instant.now(clock);
        Instant leaseUntil = claimNow.plusMillis(leaseMs);

        // Step 1: short claim transaction (no HTTP calls).
        ClaimBatch claimed = transactionTemplate.execute(status -> claimBatch(leaseOwner, claimNow, leaseUntil));
        if (claimed == null || claimed.rows().isEmpty()) {
            return new RelayStats(0, 0, 0, 0, 0);
        }

        int published = 0;
        int skipped = 0;
        int retried = 0;
        int deadLetter = 0;
        int staleFenced = 0;

        // Step 2 & 3: deliver strictly outside any DB transaction, renewing leases for remaining items.
        List<OutboxRow> rows = claimed.rows();
        for (int i = 0; i < rows.size(); i++) {
            OutboxRow row = rows.get(i);
            List<UUID> remainingIds = rows.subList(i, rows.size()).stream().map(OutboxRow::id).toList();
            if (!renewBatchLease(row.id(), remainingIds, leaseOwner)) {
                staleFenced++;
                continue;
            }

            EnvelopeResult env = buildEnvelope(row);
            if (env.merchantId() == null) {
                boolean updated = markDeadLetterIfOwned(row.id(), leaseOwner, row.retryCount() + 1, "missing_merchant_id");
                if (updated) {
                    deadLetter++;
                } else {
                    staleFenced++;
                }
                continue;
            }

            String slug = claimed.slugsByMerchant().get(env.merchantId());
            if (slug == null) {
                boolean updated = markSkippedIfOwned(row.id(), leaseOwner);
                if (updated) {
                    skipped++;
                } else {
                    staleFenced++;
                }
                continue;
            }

            HookmendClient.IngestOutcome outcome =
                    hookmendClient.ingestEvent(slug, row.id(), env.jsonBody());

            if (outcome.success()) {
                boolean updated = markPublishedIfOwned(row.id(), leaseOwner);
                if (updated) {
                    published++;
                } else {
                    staleFenced++;
                }
            } else {
                int nextCount = row.retryCount() + 1;
                String errLabel = outcome.errorCode() == null ? "delivery_failed" : outcome.errorCode();
                if (!outcome.retryable() || nextCount >= maxAttempts) {
                    boolean updated = markDeadLetterIfOwned(row.id(), leaseOwner, nextCount, errLabel);
                    if (updated) {
                        deadLetter++;
                    } else {
                        staleFenced++;
                    }
                } else {
                    long delayMs = computeBackoffWithJitterMs(nextCount, backoffBaseMs, backoffMaxMs,
                            ThreadLocalRandom.current().nextDouble());
                    Instant nextAttempt = Instant.now(clock).plusMillis(delayMs);
                    boolean updated = markRetryIfOwned(row.id(), leaseOwner, nextCount, nextAttempt, errLabel);
                    if (updated) {
                        retried++;
                    } else {
                        staleFenced++;
                    }
                }
            }
        }

        if (staleFenced > 0) {
            log.warn("Outbox relay fenced stale lease updates count={}", staleFenced);
        }
        RelayStats result = new RelayStats(claimed.rows().size(), published, skipped, retried, deadLetter);
        log.info(
                "Outbox relay batch claimed={} published={} skipped={} retried={} deadLetter={} fenced={}",
                result.claimed(), result.published(), result.skipped(), result.retried(), result.deadLetter(), staleFenced
        );
        return result;
    }

    /**
     * Claims up to {@code batchSize} due rows using a short transaction and returns active
     * endpoint slugs for their merchants. Exposed package-private for lease-fencing tests.
     */
    ClaimBatch claimBatch(String leaseOwner, Instant now, Instant leaseUntil) {
        List<OutboxRow> rows = jdbcTemplate.query(
                """
                WITH candidates AS (
                    SELECT id
                    FROM outbox_events
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= ?
                      AND (locked_until IS NULL OR locked_until <= ?)
                    ORDER BY next_attempt_at ASC, created_at ASC, id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_events o
                SET locked_by = ?, locked_until = ?
                FROM candidates c
                WHERE o.id = c.id
                RETURNING o.id, o.aggregate_id, o.event_type, o.payload::text AS payload_text, o.retry_count, o.created_at
                """,
                (rs, rowNum) -> new OutboxRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload_text"),
                        rs.getInt("retry_count"),
                        rs.getTimestamp("created_at").toInstant()
                ),
                Timestamp.from(now),
                Timestamp.from(now),
                batchSize,
                leaseOwner,
                Timestamp.from(leaseUntil)
        );

        if (rows.isEmpty()) {
            return new ClaimBatch(List.of(), Map.of());
        }

        Set<UUID> merchantIds = rows.stream()
                .map(this::extractMerchantId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());

        Map<UUID, String> slugsByMerchant = new HashMap<>();
        if (!merchantIds.isEmpty()) {
            List<UUID> idList = new ArrayList<>(merchantIds);
            String placeholders = idList.stream().map(x -> "?").collect(Collectors.joining(","));
            jdbcTemplate.query(
                    "SELECT merchant_id, hookmend_slug FROM webhook_endpoints WHERE active = TRUE AND merchant_id IN ("
                            + placeholders + ")",
                    rs -> {
                        slugsByMerchant.put(rs.getObject("merchant_id", UUID.class), rs.getString("hookmend_slug"));
                    },
                    idList.toArray()
            );
        }

        return new ClaimBatch(rows, slugsByMerchant);
    }

    boolean renewBatchLease(UUID currentId, List<UUID> remainingIds, String leaseOwner) {
        if (remainingIds.isEmpty()) {
            return false;
        }
        Instant now = Instant.now(clock);
        Instant renewedUntil = now.plusMillis(leaseMs);
        String placeholders = remainingIds.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(Timestamp.from(renewedUntil));
        params.add(leaseOwner);
        params.add(Timestamp.from(now));
        params.addAll(remainingIds);
        List<UUID> renewed = transactionTemplate.execute(status -> jdbcTemplate.query(
                "UPDATE outbox_events SET locked_until = ? "
                        + "WHERE status = 'PENDING' AND locked_by = ? AND locked_until > ? AND id IN (" + placeholders + ") "
                        + "RETURNING id",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                params.toArray()
        ));
        return renewed != null && renewed.contains(currentId);
    }

    boolean markPublishedIfOwned(UUID id, String leaseOwner) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE outbox_events
                SET status = 'PUBLISHED', last_error = NULL, locked_by = NULL, locked_until = NULL
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                id, leaseOwner
        ));
        return updated != null && updated == 1;
    }

    boolean markSkippedIfOwned(UUID id, String leaseOwner) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE outbox_events
                SET status = 'PUBLISHED', last_error = 'no_endpoint', locked_by = NULL, locked_until = NULL
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                id, leaseOwner
        ));
        return updated != null && updated == 1;
    }

    boolean markDeadLetterIfOwned(UUID id, String leaseOwner, int retryCount, String error) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE outbox_events
                SET status = 'DEAD_LETTER', retry_count = ?, last_error = ?, locked_by = NULL, locked_until = NULL
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                retryCount, error, id, leaseOwner
        ));
        return updated != null && updated == 1;
    }

    boolean markRetryIfOwned(UUID id, String leaseOwner, int retryCount, Instant nextAttempt, String error) {
        Integer updated = transactionTemplate.execute(status -> jdbcTemplate.update(
                """
                UPDATE outbox_events
                SET retry_count = ?, next_attempt_at = ?, last_error = ?, locked_by = NULL, locked_until = NULL
                WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                """,
                retryCount, Timestamp.from(nextAttempt), error, id, leaseOwner
        ));
        return updated != null && updated == 1;
    }

    public static long computeBackoffWithJitterMs(int attempt, long baseMs, long maxMs, double randomUnit) {
        int exp = Math.min(Math.max(attempt - 1, 0), 20);
        double raw = Math.min((double) maxMs, (double) baseMs * (1L << exp));
        double jittered = raw * (0.5 + Math.max(0.0, Math.min(1.0, randomUnit)) * 0.5);
        return Math.max(1L, Math.round(jittered));
    }

    private UUID extractMerchantId(OutboxRow row) {
        try {
            JsonNode payload = objectMapper.readTree(row.payloadText());
            if (payload != null && payload.isObject()) {
                JsonNode mNode = payload.get("merchantId");
                if (mNode != null && mNode.isString()) {
                    return UUID.fromString(mNode.asString());
                }
            }
        } catch (RuntimeException ignored) {
            // Handled when building envelope
        }
        return null;
    }

    private EnvelopeResult buildEnvelope(OutboxRow row) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event", row.eventType());
        UUID merchantId = null;

        try {
            JsonNode payload = objectMapper.readTree(row.payloadText());
            if (payload != null && payload.isObject()) {
                for (Map.Entry<String, JsonNode> entry : payload.properties()) {
                    envelope.put(entry.getKey(), entry.getValue());
                }
                JsonNode mNode = payload.get("merchantId");
                if (mNode != null && mNode.isString()) {
                    merchantId = UUID.fromString(mNode.asString());
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to row metadata
        }

        envelope.putIfAbsent("eventId", row.id().toString());
        envelope.putIfAbsent("paymentId", row.aggregateId().toString());
        if (!envelope.containsKey("occurredAt")) {
            Object createdAt = envelope.get("createdAt");
            envelope.put("occurredAt", createdAt != null ? createdAt : row.createdAt().toString());
        }

        return new EnvelopeResult(merchantId, objectMapper.writeValueAsString(envelope));
    }

    record ClaimBatch(List<OutboxRow> rows, Map<UUID, String> slugsByMerchant) {
    }

    record OutboxRow(
            UUID id,
            UUID aggregateId,
            String eventType,
            String payloadText,
            int retryCount,
            Instant createdAt
    ) {
    }

    private record EnvelopeResult(UUID merchantId, String jsonBody) {
    }

    public record RelayStats(int claimed, int published, int skipped, int retried, int deadLetter) {
    }
}
