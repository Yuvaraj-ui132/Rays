package com.rays.payments.api;

import com.rays.payments.auth.ApiKeyGenerator;
import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Shared atomic idempotency reservation, replay, reuse detection, and expiry logic
 * scoped to {@code (merchant_id, key)} inside the caller's database transaction.
 */
@Component
public class IdempotencyHelper {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final long ttlHours;

    public IdempotencyHelper(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.ttlHours = properties.getIdempotency().getTtlHours();
    }

    public String hashCanonical(Map<String, Object> canonicalFields) {
        return ApiKeyGenerator.sha256Hex(objectMapper.writeValueAsString(canonicalFields));
    }

    /**
     * Reserves {@code (merchantId, idempotencyKey)} using the database unique constraint.
     * Must be invoked inside an active transaction.
     */
    public Reservation reserveOrReplay(
            UUID merchantId,
            String idempotencyKey,
            String requestHash,
            Instant now) {
        return reserveOrReplay(merchantId, idempotencyKey, requestHash, now, null);
    }

    /**
     * Reserves {@code (merchantId, idempotencyKey)} with an optional in-progress lease
     * ({@code inProgressUntil}) for multi-transaction endpoints that perform HTTP outside the TX.
     *
     * <p>When an existing row has {@code response_status IS NULL}:</p>
     * <ul>
     *   <li>If {@code requestHash} differs, immediately throws {@code 422 IDEMPOTENCY_KEY_REUSED}.</li>
     *   <li>If {@code requestHash} matches and {@code in_progress_until} has expired, extends the
     *       lease and returns a resumed reservation ({@code resumed() == true}) so the caller can
     *       safely complete the operation after a crash.</li>
     *   <li>Otherwise throws {@code 409 IDEMPOTENCY_IN_PROGRESS}.</li>
     * </ul>
     */
    public Reservation reserveOrReplay(
            UUID merchantId,
            String idempotencyKey,
            String requestHash,
            Instant now,
            Instant inProgressUntil) {
        Instant expiresAt = now.plusSeconds(ttlHours * 3600L);
        UUID reservationId = UUID.randomUUID();
        Timestamp inProgressTs = inProgressUntil == null ? null : Timestamp.from(inProgressUntil);
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (id, merchant_id, key, request_hash, in_progress_until, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (merchant_id, key) DO NOTHING
                """,
                reservationId,
                merchantId,
                idempotencyKey,
                requestHash,
                inProgressTs,
                Timestamp.from(now),
                Timestamp.from(expiresAt)
        );

        if (inserted == 1) {
            return new Reservation(reservationId, null, false);
        }

        IdempotencyRow existing = jdbcTemplate.queryForObject(
                """
                SELECT id, request_hash, response_status, response_body::text AS response_body_text,
                       in_progress_until, expires_at
                FROM idempotency_keys
                WHERE merchant_id = ? AND key = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> {
                    Timestamp leaseTs = rs.getTimestamp("in_progress_until");
                    return new IdempotencyRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("request_hash").trim(),
                            (Integer) rs.getObject("response_status"),
                            rs.getString("response_body_text"),
                            leaseTs == null ? null : leaseTs.toInstant(),
                            rs.getTimestamp("expires_at").toInstant()
                    );
                },
                merchantId,
                idempotencyKey
        );

        if (existing == null) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                    "Request with this Idempotency-Key is in progress", 1);
        }

        if (!existing.expiresAt().isAfter(now)) {
            jdbcTemplate.update(
                    """
                    UPDATE idempotency_keys
                    SET request_hash = ?, response_status = NULL, response_body = NULL,
                        in_progress_until = ?, created_at = ?, expires_at = ?
                    WHERE id = ?
                    """,
                    requestHash,
                    inProgressTs,
                    Timestamp.from(now),
                    Timestamp.from(expiresAt),
                    existing.id()
            );
            return new Reservation(existing.id(), null, false);
        }

        boolean sameHash = MessageDigest.isEqual(
                requestHash.getBytes(StandardCharsets.UTF_8),
                existing.requestHash().getBytes(StandardCharsets.UTF_8)
        );
        if (!sameHash) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request payload");
        }

        if (existing.responseStatus() == null) {
            if (existing.inProgressUntil() != null && !existing.inProgressUntil().isAfter(now)) {
                jdbcTemplate.update(
                        "UPDATE idempotency_keys SET in_progress_until = ? WHERE id = ?",
                        inProgressTs,
                        existing.id()
                );
                return new Reservation(existing.id(), null, true);
            }
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                    "Request with this Idempotency-Key is in progress", 1);
        }

        return new Reservation(existing.id(), new StoredResult(existing.responseStatus(), existing.responseBody(), true), false);
    }

    public void storeResponse(UUID keyRowId, int status, String responseJson) {
        jdbcTemplate.update(
                """
                UPDATE idempotency_keys
                SET response_status = ?, response_body = ?::jsonb, in_progress_until = NULL
                WHERE id = ?
                """,
                status,
                responseJson,
                keyRowId
        );
    }

    private record IdempotencyRow(
            UUID id,
            String requestHash,
            Integer responseStatus,
            String responseBody,
            Instant inProgressUntil,
            Instant expiresAt
    ) {
    }

    public record Reservation(UUID keyRowId, StoredResult replay, boolean resumed) {
        public Reservation(UUID keyRowId, StoredResult replay) {
            this(keyRowId, replay, false);
        }

        public boolean isReplay() {
            return replay != null;
        }
    }

    public record StoredResult(int status, String bodyJson, boolean replayed) {
    }
}
