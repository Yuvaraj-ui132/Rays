package com.rayspay.payments.api;

import com.rayspay.payments.common.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;

/**
 * Periodically removes expired {@code idempotency_keys} rows in bounded batches.
 */
@Component
public class IdempotencyKeyCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyCleanupScheduler.class);

    private final JdbcTemplate jdbcTemplate;
    private final int batchSize;
    private final Clock clock = Clock.systemUTC();

    public IdempotencyKeyCleanupScheduler(JdbcTemplate jdbcTemplate, PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.batchSize = Math.max(1, properties.getIdempotency().getCleanupBatchSize());
    }

    @Scheduled(fixedDelayString = "${payments.idempotency.cleanup-interval-ms:300000}")
    @Transactional
    public void cleanupExpiredKeys() {
        int deleted = deleteExpiredBatch(Instant.now(clock), batchSize);
        if (deleted > 0) {
            log.info("Deleted {} expired idempotency key row(s)", deleted);
        }
    }

    @Transactional
    public int deleteExpiredBatch(Instant now, int limit) {
        return jdbcTemplate.update(
                """
                DELETE FROM idempotency_keys
                WHERE id IN (
                    SELECT id FROM idempotency_keys
                    WHERE expires_at <= ?
                    ORDER BY expires_at ASC
                    LIMIT ?
                )
                """,
                Timestamp.from(now),
                Math.max(1, limit)
        );
    }
}
