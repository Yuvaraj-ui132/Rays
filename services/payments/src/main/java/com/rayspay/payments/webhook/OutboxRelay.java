package com.rayspay.payments.webhook;

import com.rayspay.payments.common.PaymentsProperties;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Claims {@code PENDING} {@code outbox_events} rows with {@code FOR UPDATE SKIP LOCKED}
 * and delivers them to hookmend {@code POST /ingest/m-<merchantId>} with at-least-once
 * guarantees, exponential backoff with jitter, and crash-safe commit semantics.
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
    }

    public RelayStats relayOnce() {
        RelayStats stats = transactionTemplate.execute(status -> {
            Instant now = Instant.now(clock);
            List<OutboxRow> rows = jdbcTemplate.query(
                    """
                    SELECT id, aggregate_id, event_type, payload::text AS payload_text, retry_count, created_at
                    FROM outbox_events
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY next_attempt_at ASC, created_at ASC, id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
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
                    batchSize
            );

            int published = 0;
            int skipped = 0;
            int retried = 0;
            int deadLetter = 0;

            for (OutboxRow row : rows) {
                EnvelopeResult env = buildEnvelope(row);
                if (env.merchantId() == null) {
                    markDeadLetter(row.id(), row.retryCount() + 1, "missing_merchant_id");
                    deadLetter++;
                    continue;
                }

                List<String> slugs = jdbcTemplate.query(
                        """
                        SELECT hookmend_slug
                        FROM webhook_endpoints
                        WHERE merchant_id = ? AND active = TRUE
                        LIMIT 1
                        """,
                        (rs, rowNum) -> rs.getString("hookmend_slug"),
                        env.merchantId()
                );

                if (slugs.isEmpty()) {
                    jdbcTemplate.update(
                            "UPDATE outbox_events SET status = 'PUBLISHED', last_error = 'no_endpoint' WHERE id = ?",
                            row.id()
                    );
                    skipped++;
                    continue;
                }

                HookmendClient.IngestOutcome outcome =
                        hookmendClient.ingestEvent(slugs.getFirst(), row.id(), env.jsonBody());

                if (outcome.success()) {
                    jdbcTemplate.update(
                            "UPDATE outbox_events SET status = 'PUBLISHED', last_error = NULL WHERE id = ?",
                            row.id()
                    );
                    published++;
                } else {
                    int nextCount = row.retryCount() + 1;
                    String errLabel = outcome.errorCode() == null ? "delivery_failed" : outcome.errorCode();
                    if (!outcome.retryable() || nextCount >= maxAttempts) {
                        markDeadLetter(row.id(), nextCount, errLabel);
                        deadLetter++;
                    } else {
                        long delayMs = computeBackoffWithJitterMs(nextCount, backoffBaseMs, backoffMaxMs,
                                ThreadLocalRandom.current().nextDouble());
                        Instant nextAttempt = now.plusMillis(delayMs);
                        jdbcTemplate.update(
                                """
                                UPDATE outbox_events
                                SET retry_count = ?, next_attempt_at = ?, last_error = ?
                                WHERE id = ?
                                """,
                                nextCount,
                                Timestamp.from(nextAttempt),
                                errLabel,
                                row.id()
                        );
                        retried++;
                    }
                }
            }

            return new RelayStats(rows.size(), published, skipped, retried, deadLetter);
        });

        RelayStats result = stats == null ? new RelayStats(0, 0, 0, 0, 0) : stats;
        if (result.claimed() > 0) {
            log.info(
                    "Outbox relay batch claimed={} published={} skipped={} retried={} deadLetter={}",
                    result.claimed(), result.published(), result.skipped(), result.retried(), result.deadLetter()
            );
        }
        return result;
    }

    public static long computeBackoffWithJitterMs(int attempt, long baseMs, long maxMs, double randomUnit) {
        int exp = Math.min(Math.max(attempt - 1, 0), 20);
        double raw = Math.min((double) maxMs, (double) baseMs * (1L << exp));
        double jittered = raw * (0.5 + Math.max(0.0, Math.min(1.0, randomUnit)) * 0.5);
        return Math.max(1L, Math.round(jittered));
    }

    private void markDeadLetter(UUID id, int retryCount, String error) {
        jdbcTemplate.update(
                "UPDATE outbox_events SET status = 'DEAD_LETTER', retry_count = ?, last_error = ? WHERE id = ?",
                retryCount, error, id
        );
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

    private record OutboxRow(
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
