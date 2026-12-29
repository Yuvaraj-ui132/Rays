package com.rays.payments.webhook;

import com.rays.payments.api.IdempotencyHelper;
import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Manages merchant webhook endpoints (one active endpoint per merchant in v1)
 * and keeps hookmend sources synchronized idempotently WITHOUT holding any
 * database transaction or connection open during outbound Hookmend HTTP calls.
 *
 * <p>Concurrency and crash safety use a per-merchant monotonic {@code sync_version}
 * and durable {@code webhook_sync_ops} intent rows reconciled by {@link WebhookSyncReconciler}.</p>
 */
@Service
public class WebhookEndpointService {

    private static final Logger log = LoggerFactory.getLogger(WebhookEndpointService.class);
    private static final String SCHEMA_STATUS_PENDING = "pending";
    private static final String SCHEMA_STATUS_PROVISIONED = "provisioned";
    private static final String SCHEMA_STATUS_FAILED = "failed";
    private static final int MAX_SCHEMA_ERROR_LEN = 255;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final IdempotencyHelper idempotencyHelper;
    private final HookmendClient hookmendClient;
    private final long leaseMs;
    private final Clock clock = Clock.systemUTC();

    public WebhookEndpointService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            IdempotencyHelper idempotencyHelper,
            HookmendClient hookmendClient,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.idempotencyHelper = idempotencyHelper;
        this.hookmendClient = hookmendClient;
        this.leaseMs = Math.max(100L, properties.getWebhookSync().getLeaseMs());
    }

    /**
     * Registers or updates a merchant webhook endpoint using three short DB phases with
     * all Hookmend HTTP calls strictly outside database transactions:
     * <ol>
     *   <li>Short TX: reserve idempotency key, allocate monotonic {@code sync_version},
     *       record leased {@code PENDING UPSERT} op in {@code webhook_sync_ops}.</li>
     *   <li>No TX: call Hookmend {@code upsertMerchantSource}. On failure, mark op {@code FAILED}
     *       and release the uncommitted idempotency reservation so callers can retry cleanly.</li>
     *   <li>Short TX: apply result respecting {@code sync_version} (re-enqueueing a reconciler op
     *       if a newer registration/delete raced ahead), then provision schemas strictly outside TX.</li>
     * </ol>
     */
    public RegistrationResult registerEndpoint(UUID merchantId, String idempotencyKey, String validatedUrl) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/webhook-endpoints");
        canonical.put("url", validatedUrl);
        String requestHash = idempotencyHelper.hashCanonical(canonical);
        String slug = HookmendClient.sourceSlugForMerchant(merchantId);
        String leaseOwner = "wh-reg-" + UUID.randomUUID();
        Instant leaseUntil = now.plusMillis(leaseMs);

        // Phase 1: short TX to reserve idempotency key and durable sync intent (zero HTTP).
        IntentOutcome intent = transactionTemplate.execute(status -> {
            IdempotencyHelper.Reservation reservation =
                    idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now, leaseUntil);
            if (reservation.isReplay()) {
                return new IntentOutcome(
                        null, null, 0L,
                        new RegistrationResult(reservation.replay().status(), reservation.replay().bodyJson(), true)
                );
            }

            acquireMerchantWebhookLock(merchantId);

            if (reservation.resumed()) {
                // Crashed after Phase 1 committed and before response was stored: inspect existing op first
                // so a retry with the same key never creates a duplicate endpoint row.
                List<ExistingOpRow> prevOps = jdbcTemplate.query(
                        """
                        SELECT id, status, target_endpoint_id, sync_version, locked_until
                        FROM webhook_sync_ops
                        WHERE idempotency_key_row_id = ?
                        ORDER BY created_at DESC
                        LIMIT 1
                        FOR UPDATE
                        """,
                        (rs, rowNum) -> {
                            Timestamp lu = rs.getTimestamp("locked_until");
                            return new ExistingOpRow(
                                    rs.getObject("id", UUID.class),
                                    rs.getString("status"),
                                    rs.getObject("target_endpoint_id", UUID.class),
                                    rs.getLong("sync_version"),
                                    lu == null ? null : lu.toInstant()
                            );
                        },
                        reservation.keyRowId()
                );
                if (!prevOps.isEmpty()) {
                    ExistingOpRow prev = prevOps.getFirst();
                    if ("COMPLETED".equals(prev.status()) && prev.targetEndpointId() != null) {
                        List<WebhookEndpointResponse> existingEp = jdbcTemplate.query(
                                """
                                SELECT id, url, active, hookmend_slug, schema_status, schema_last_error, created_at, updated_at
                                FROM webhook_endpoints WHERE id = ?
                                """,
                                WebhookEndpointService::mapResponse,
                                prev.targetEndpointId()
                        );
                        if (!existingEp.isEmpty()) {
                            String json = objectMapper.writeValueAsString(existingEp.getFirst());
                            idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.CREATED.value(), json);
                            return new IntentOutcome(null, null, 0L,
                                    new RegistrationResult(HttpStatus.CREATED.value(), json, true));
                        }
                    } else if ("PENDING".equals(prev.status())) {
                        if (prev.lockedUntil() != null && prev.lockedUntil().isAfter(now)) {
                            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                                    "Request with this Idempotency-Key is in progress", 1);
                        }
                        // Reclaim expired op with same sync_version.
                        jdbcTemplate.update(
                                """
                                UPDATE webhook_sync_ops
                                SET locked_by = ?, locked_until = ?, next_attempt_at = ?, updated_at = ?
                                WHERE id = ? AND status = 'PENDING'
                                """,
                                leaseOwner, Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now),
                                prev.id()
                        );
                        return new IntentOutcome(prev.id(), reservation.keyRowId(), prev.syncVersion(), null);
                    }
                }
            }

            long nextVersion = nextSyncVersion(merchantId);
            UUID opId = UUID.randomUUID();
            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_sync_ops (
                        id, merchant_id, idempotency_key_row_id, op_type, url, hookmend_slug, sync_version,
                        status, retry_count, next_attempt_at, locked_by, locked_until, created_at, updated_at
                    )
                    VALUES (?, ?, ?, 'UPSERT', ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?, ?)
                    """,
                    opId, merchantId, reservation.keyRowId(), validatedUrl, slug, nextVersion,
                    Timestamp.from(now), leaseOwner, Timestamp.from(leaseUntil),
                    Timestamp.from(now), Timestamp.from(now)
            );
            return new IntentOutcome(opId, reservation.keyRowId(), nextVersion, null);
        });

        if (intent == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Failed to register webhook endpoint");
        }
        if (intent.replayResult() != null) {
            return intent.replayResult();
        }

        // Phase 2: call Hookmend strictly outside any DB transaction.
        HookmendClient.HookmendSource source;
        try {
            source = hookmendClient.upsertMerchantSource(merchantId, validatedUrl);
        } catch (RuntimeException ex) {
            String errCode = ex instanceof ApiException api ? api.getCode() : ex.getClass().getSimpleName();
            transactionTemplate.executeWithoutResult(status -> {
                jdbcTemplate.update(
                        """
                        UPDATE webhook_sync_ops
                        SET status = 'FAILED', last_error = ?, locked_by = NULL, locked_until = NULL, updated_at = ?
                        WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                        """,
                        truncateError(errCode),
                        Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                        intent.opId(), leaseOwner
                );
                // Release uncommitted idempotency reservation so the same key can retry cleanly.
                jdbcTemplate.update(
                        "DELETE FROM idempotency_keys WHERE id = ? AND response_status IS NULL",
                        intent.idempotencyKeyRowId()
                );
            });
            throw ex;
        }

        // Phase 3: short TX to commit endpoint row (monotonic sync_version guarded).
        CommitOutcome committed = transactionTemplate.execute(status -> {
            acquireMerchantWebhookLock(merchantId);
            Instant commitNow = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            UUID endpointId = UUID.randomUUID();
            boolean isLatest = isLatestVersion(merchantId, intent.syncVersion());

            if (isLatest) {
                jdbcTemplate.update(
                        """
                        UPDATE webhook_endpoints
                        SET active = FALSE, updated_at = ?
                        WHERE merchant_id = ? AND active = TRUE
                        """,
                        Timestamp.from(commitNow),
                        merchantId
                );
            }

            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_endpoints (
                        id, merchant_id, url, hookmend_source_id, hookmend_slug,
                        active, sync_version, schema_status, schema_last_error, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                    """,
                    endpointId,
                    merchantId,
                    validatedUrl,
                    source.id(),
                    source.slug(),
                    isLatest,
                    intent.syncVersion(),
                    SCHEMA_STATUS_PENDING,
                    Timestamp.from(commitNow),
                    Timestamp.from(commitNow)
            );

            jdbcTemplate.update(
                    """
                    UPDATE webhook_sync_ops
                    SET status = 'COMPLETED', target_endpoint_id = ?, hookmend_source_id = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    endpointId, source.id(), Timestamp.from(commitNow), intent.opId(), leaseOwner
            );

            if (!isLatest) {
                // Our stale HTTP call may have overwritten Hookmend; enqueue a repair op for the winning state.
                enqueueRepairForWinningState(merchantId, commitNow);
            }

            WebhookEndpointResponse initialResponse = new WebhookEndpointResponse(
                    endpointId, validatedUrl, isLatest, source.slug(), SCHEMA_STATUS_PENDING, null, commitNow, commitNow);
            String initialJson = objectMapper.writeValueAsString(initialResponse);
            idempotencyHelper.storeResponse(intent.idempotencyKeyRowId(), HttpStatus.CREATED.value(), initialJson);

            return new CommitOutcome(endpointId, isLatest, commitNow);
        });

        if (committed == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Failed to finalize webhook endpoint registration");
        }

        // Phase 4: provision schemas strictly outside any database transaction.
        ProvisionOutcome provisioned = committed.active()
                ? provisionAndRecordSchemas(committed.endpointId(), source.id())
                : new ProvisionOutcome(new HookmendClient.SchemaProvisionSummary(0, 0, 0, List.of()),
                        SCHEMA_STATUS_PENDING, null);

        WebhookEndpointResponse storedResponse = new WebhookEndpointResponse(
                committed.endpointId(),
                validatedUrl,
                committed.active(),
                source.slug(),
                provisioned.schemaStatus(),
                provisioned.schemaLastError(),
                committed.createdAt(),
                committed.createdAt()
        );
        // Never persist outgoingSecret in idempotency_keys; replays must not return the secret.
        String storedJson = objectMapper.writeValueAsString(storedResponse);
        idempotencyHelper.storeResponse(intent.idempotencyKeyRowId(), HttpStatus.CREATED.value(), storedJson);

        String outgoingSecret = source.outgoingSecret();
        if (outgoingSecret != null && !outgoingSecret.isBlank()) {
            WebhookEndpointCreatedResponse createdResponse = new WebhookEndpointCreatedResponse(
                    committed.endpointId(),
                    validatedUrl,
                    committed.active(),
                    source.slug(),
                    provisioned.schemaStatus(),
                    provisioned.schemaLastError(),
                    committed.createdAt(),
                    committed.createdAt(),
                    outgoingSecret
            );
            return new RegistrationResult(
                    HttpStatus.CREATED.value(),
                    objectMapper.writeValueAsString(createdResponse),
                    false
            );
        }
        return new RegistrationResult(HttpStatus.CREATED.value(), storedJson, false);
    }

    /**
     * Completes a leased {@code UPSERT} reconciliation op after Hookmend succeeded outside any TX.
     * Returns the inserted endpoint ID if it became active (so the caller can provision schemas outside TX),
     * or {@code null} if a newer registration/delete superseded it.
     */
    UUID completeUpsertOp(
            UUID opId,
            String leaseOwner,
            UUID merchantId,
            long syncVersion,
            String url,
            HookmendClient.HookmendSource source) {
        return transactionTemplate.execute(status -> {
            acquireMerchantWebhookLock(merchantId);
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);

            Integer ownsLease = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM webhook_sync_ops WHERE id = ? AND status = 'PENDING' AND locked_by = ?",
                    Integer.class, opId, leaseOwner
            );
            if (ownsLease == null || ownsLease == 0) {
                return null;
            }

            List<UUID> idemRowIds = jdbcTemplate.query(
                    "SELECT idempotency_key_row_id FROM webhook_sync_ops WHERE id = ? AND idempotency_key_row_id IS NOT NULL",
                    (rs, rowNum) -> rs.getObject("idempotency_key_row_id", UUID.class),
                    opId
            );

            boolean isLatest = isLatestVersion(merchantId, syncVersion);
            UUID endpointId = UUID.randomUUID();
            if (isLatest) {
                jdbcTemplate.update(
                        "UPDATE webhook_endpoints SET active = FALSE, updated_at = ? WHERE merchant_id = ? AND active = TRUE",
                        Timestamp.from(now), merchantId
                );
            }
            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_endpoints (
                        id, merchant_id, url, hookmend_source_id, hookmend_slug,
                        active, sync_version, schema_status, schema_last_error, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                    """,
                    endpointId, merchantId, url, source.id(), source.slug(),
                    isLatest, syncVersion, SCHEMA_STATUS_PENDING, Timestamp.from(now), Timestamp.from(now)
            );
            if (!isLatest) {
                enqueueRepairForWinningState(merchantId, now);
            }

            jdbcTemplate.update(
                    """
                    UPDATE webhook_sync_ops
                    SET status = 'COMPLETED', target_endpoint_id = ?, hookmend_source_id = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    endpointId, source.id(), Timestamp.from(now), opId, leaseOwner
            );

            if (!idemRowIds.isEmpty()) {
                // Store non-secret response so a later client retry with the same Idempotency-Key replays 201 cleanly.
                WebhookEndpointResponse resp = new WebhookEndpointResponse(
                        endpointId, url, isLatest, source.slug(), SCHEMA_STATUS_PENDING, null, now, now);
                jdbcTemplate.update(
                        """
                        UPDATE idempotency_keys
                        SET response_status = ?, response_body = ?::jsonb, in_progress_until = NULL
                        WHERE id = ? AND response_status IS NULL
                        """,
                        HttpStatus.CREATED.value(), objectMapper.writeValueAsString(resp), idemRowIds.getFirst()
                );
            }
            return isLatest ? endpointId : null;
        });
    }

    /**
     * Rotates the outgoing signing secret for an active merchant-owned webhook endpoint.
     * Intentionally NOT {@code @Transactional} so no database connection or transaction is
     * held open while calling Hookmend. Never persists or logs the returned secret.
     */
    public RotateSecretResponse rotateSecret(UUID merchantId, UUID endpointId) {
        List<RotateEndpointRow> rows = jdbcTemplate.query(
                """
                SELECT id, hookmend_slug, active
                FROM webhook_endpoints
                WHERE id = ? AND merchant_id = ?
                """,
                (rs, rowNum) -> new RotateEndpointRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("hookmend_slug"),
                        rs.getBoolean("active")
                ),
                endpointId,
                merchantId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Webhook endpoint not found");
        }
        RotateEndpointRow row = rows.getFirst();
        if (!row.active()) {
            throw new ApiException(HttpStatus.CONFLICT, "ENDPOINT_INACTIVE",
                    "Cannot rotate secret for an inactive webhook endpoint");
        }

        String outgoingSecret = hookmendClient.rotateOutgoingSecret(row.hookmendSlug());
        Instant rotatedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update(
                "UPDATE webhook_endpoints SET updated_at = ? WHERE id = ? AND merchant_id = ?",
                Timestamp.from(rotatedAt),
                endpointId,
                merchantId
        );
        return new RotateSecretResponse(endpointId, row.hookmendSlug(), outgoingSecret, rotatedAt);
    }

    @Transactional(readOnly = true)
    public List<WebhookEndpointResponse> listEndpoints(UUID merchantId) {
        return jdbcTemplate.query(
                """
                SELECT id, url, active, hookmend_slug, schema_status, schema_last_error, created_at, updated_at
                FROM webhook_endpoints
                WHERE merchant_id = ?
                ORDER BY created_at DESC, id DESC
                """,
                WebhookEndpointService::mapResponse,
                merchantId
        );
    }

    /**
     * Soft-deletes an endpoint inside a short transaction (recording a durable {@code DELETE}
     * intent in {@code webhook_sync_ops}), then calls Hookmend {@code deactivateSource} strictly
     * outside any DB transaction. On crash or transient Hookmend error, {@link WebhookSyncReconciler}
     * finishes the deactivation idempotently while respecting monotonic {@code sync_version}.
     */
    public void deleteEndpoint(UUID merchantId, UUID endpointId) {
        String leaseOwner = "wh-del-" + UUID.randomUUID();
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plusMillis(leaseMs);

        DeleteIntent intent = transactionTemplate.execute(status -> {
            List<EndpointRow> rows = jdbcTemplate.query(
                    """
                    SELECT id, hookmend_source_id, hookmend_slug, active
                    FROM webhook_endpoints
                    WHERE id = ? AND merchant_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new EndpointRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("hookmend_source_id"),
                            rs.getString("hookmend_slug"),
                            rs.getBoolean("active")
                    ),
                    endpointId,
                    merchantId
            );
            if (rows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Webhook endpoint not found");
            }
            EndpointRow row = rows.getFirst();
            if (!row.active()) {
                return null;
            }

            acquireMerchantWebhookLock(merchantId);
            long nextVersion = nextSyncVersion(merchantId);
            UUID opId = UUID.randomUUID();

            jdbcTemplate.update(
                    "UPDATE webhook_endpoints SET active = FALSE, sync_version = ?, updated_at = ? WHERE id = ?",
                    nextVersion, Timestamp.from(now), endpointId
            );
            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_sync_ops (
                        id, merchant_id, op_type, target_endpoint_id, hookmend_source_id, hookmend_slug,
                        sync_version, status, retry_count, next_attempt_at, locked_by, locked_until,
                        created_at, updated_at
                    )
                    VALUES (?, ?, 'DELETE', ?, ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?, ?)
                    """,
                    opId, merchantId, endpointId, row.hookmendSourceId(), row.hookmendSlug(),
                    nextVersion, Timestamp.from(now), leaseOwner, Timestamp.from(leaseUntil),
                    Timestamp.from(now), Timestamp.from(now)
            );
            return new DeleteIntent(opId, row.hookmendSourceId(), nextVersion);
        });

        if (intent == null) {
            return;
        }

        // Call Hookmend strictly outside any DB transaction.
        try {
            hookmendClient.deactivateSource(intent.hookmendSourceId());
        } catch (RuntimeException ex) {
            String errCode = ex instanceof ApiException api ? api.getCode() : ex.getClass().getSimpleName();
            transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                    """
                    UPDATE webhook_sync_ops
                    SET retry_count = retry_count + 1, next_attempt_at = ?, last_error = ?,
                        locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    Timestamp.from(Instant.now(clock).plusMillis(500L)),
                    truncateError(errCode),
                    Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                    intent.opId(), leaseOwner
            ));
            throw ex;
        }

        completeDeleteOp(intent.opId(), leaseOwner, merchantId, intent.syncVersion());
    }

    void completeDeleteOp(UUID opId, String leaseOwner, UUID merchantId, long syncVersion) {
        transactionTemplate.executeWithoutResult(status -> {
            acquireMerchantWebhookLock(merchantId);
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            int updated = jdbcTemplate.update(
                    """
                    UPDATE webhook_sync_ops
                    SET status = 'COMPLETED', locked_by = NULL, locked_until = NULL, updated_at = ?
                    WHERE id = ? AND status = 'PENDING' AND locked_by = ?
                    """,
                    Timestamp.from(now), opId, leaseOwner
            );
            if (updated == 1 && !isLatestVersion(merchantId, syncVersion)) {
                // A newer registration won while deactivate was in flight; re-sync the winning active URL.
                enqueueRepairForWinningState(merchantId, now);
            }
        });
    }

    private void acquireMerchantWebhookLock(UUID merchantId) {
        // Short transaction-scoped lock ONLY (never held across HTTP calls).
        jdbcTemplate.queryForObject(
                "SELECT pg_advisory_xact_lock(hashtextextended('wh:' || ?, 0))",
                Object.class,
                merchantId.toString()
        );
    }

    private long nextSyncVersion(UUID merchantId) {
        Long maxOp = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(sync_version), 0) FROM webhook_sync_ops WHERE merchant_id = ?",
                Long.class, merchantId
        );
        Long maxEp = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(sync_version), 0) FROM webhook_endpoints WHERE merchant_id = ?",
                Long.class, merchantId
        );
        return Math.max(maxOp == null ? 0L : maxOp, maxEp == null ? 0L : maxEp) + 1L;
    }

    private boolean isLatestVersion(UUID merchantId, long syncVersion) {
        Long maxCommitted = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(sync_version), 0) FROM webhook_endpoints WHERE merchant_id = ?",
                Long.class, merchantId
        );
        return syncVersion >= (maxCommitted == null ? 0L : maxCommitted);
    }

    private void enqueueRepairForWinningState(UUID merchantId, Instant now) {
        List<ActiveEndpointRow> active = jdbcTemplate.query(
                """
                SELECT id, url, hookmend_source_id, hookmend_slug, sync_version
                FROM webhook_endpoints
                WHERE merchant_id = ? AND active = TRUE
                LIMIT 1
                """,
                (rs, rowNum) -> new ActiveEndpointRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("url"),
                        rs.getString("hookmend_source_id"),
                        rs.getString("hookmend_slug"),
                        rs.getLong("sync_version")
                ),
                merchantId
        );
        long repairVersion = nextSyncVersion(merchantId);
        if (!active.isEmpty()) {
            ActiveEndpointRow ep = active.getFirst();
            jdbcTemplate.update(
                    "UPDATE webhook_endpoints SET sync_version = ?, updated_at = ? WHERE id = ?",
                    repairVersion, Timestamp.from(now), ep.id()
            );
            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_sync_ops (
                        id, merchant_id, op_type, target_endpoint_id, url, hookmend_source_id, hookmend_slug,
                        sync_version, status, retry_count, next_attempt_at, created_at, updated_at
                    )
                    VALUES (?, ?, 'UPSERT', ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, ?)
                    """,
                    UUID.randomUUID(), merchantId, ep.id(), ep.url(), ep.hookmendSourceId(), ep.hookmendSlug(),
                    repairVersion, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
            );
        } else {
            List<String> latestSource = jdbcTemplate.query(
                    """
                    SELECT hookmend_source_id FROM webhook_endpoints
                    WHERE merchant_id = ? ORDER BY sync_version DESC, updated_at DESC LIMIT 1
                    """,
                    (rs, rowNum) -> rs.getString("hookmend_source_id"),
                    merchantId
            );
            if (!latestSource.isEmpty()) {
                jdbcTemplate.update(
                        """
                        INSERT INTO webhook_sync_ops (
                            id, merchant_id, op_type, hookmend_source_id, hookmend_slug,
                            sync_version, status, retry_count, next_attempt_at, created_at, updated_at
                        )
                        VALUES (?, ?, 'DELETE', ?, ?, ?, 'PENDING', 0, ?, ?, ?)
                        """,
                        UUID.randomUUID(), merchantId, latestSource.getFirst(),
                        HookmendClient.sourceSlugForMerchant(merchantId),
                        repairVersion, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
                );
            }
        }
    }

    private static String truncateError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "sync_failed";
        }
        return raw.length() > MAX_SCHEMA_ERROR_LEN ? raw.substring(0, MAX_SCHEMA_ERROR_LEN) : raw;
    }

    private static WebhookEndpointResponse mapResponse(ResultSet rs, int rowNum) throws SQLException {
        return new WebhookEndpointResponse(
                rs.getObject("id", UUID.class),
                rs.getString("url"),
                rs.getBoolean("active"),
                rs.getString("hookmend_slug"),
                rs.getString("schema_status"),
                rs.getString("schema_last_error"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    ProvisionOutcome provisionAndRecordSchemas(UUID endpointId, String sourceId) {
        HookmendClient.SchemaProvisionSummary summary = hookmendClient.provisionAllSchemas(sourceId);
        String status = summary.failed() == 0 ? SCHEMA_STATUS_PROVISIONED : SCHEMA_STATUS_FAILED;
        String lastError = null;
        if (summary.failed() > 0) {
            String raw = "failed_event_types:" + String.join(",", summary.failedEventTypes());
            lastError = raw.length() > MAX_SCHEMA_ERROR_LEN ? raw.substring(0, MAX_SCHEMA_ERROR_LEN) : raw;
            log.warn(
                    "Hookmend schema provisioning incomplete sourceId={} created={} existing={} failed={}",
                    sourceId, summary.created(), summary.alreadyExists(), summary.failed()
            );
        }
        jdbcTemplate.update(
                """
                UPDATE webhook_endpoints
                SET schema_status = ?, schema_last_error = ?, updated_at = ?
                WHERE id = ?
                """,
                status,
                lastError,
                Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                endpointId
        );
        return new ProvisionOutcome(summary, status, lastError);
    }

    /**
     * Backfills draft-07 event schemas on Hookmend for every active merchant source.
     * Safe to run repeatedly because {@code 409 SCHEMA_EXISTS} is treated as success.
     */
    public BackfillResult backfillSchemas() {
        List<ActiveEndpointSource> sources = jdbcTemplate.query(
                "SELECT id, hookmend_source_id FROM webhook_endpoints WHERE active = TRUE ORDER BY hookmend_source_id ASC",
                (rs, rowNum) -> new ActiveEndpointSource(
                        rs.getObject("id", UUID.class),
                        rs.getString("hookmend_source_id")
                )
        );
        int created = 0;
        int alreadyExists = 0;
        int failed = 0;
        for (ActiveEndpointSource active : sources) {
            ProvisionOutcome outcome = provisionAndRecordSchemas(active.endpointId(), active.hookmendSourceId());
            created += outcome.summary().created();
            alreadyExists += outcome.summary().alreadyExists();
            failed += outcome.summary().failed();
        }
        return new BackfillResult(sources.size(), created, alreadyExists, failed);
    }

    private record ExistingOpRow(
            UUID id, String status, UUID targetEndpointId, long syncVersion, Instant lockedUntil
    ) {
    }

    private record IntentOutcome(
            UUID opId,
            UUID idempotencyKeyRowId,
            long syncVersion,
            RegistrationResult replayResult
    ) {
    }

    private record CommitOutcome(UUID endpointId, boolean active, Instant createdAt) {
    }

    private record DeleteIntent(UUID opId, String hookmendSourceId, long syncVersion) {
    }

    private record ActiveEndpointRow(
            UUID id, String url, String hookmendSourceId, String hookmendSlug, long syncVersion
    ) {
    }

    record ProvisionOutcome(
            HookmendClient.SchemaProvisionSummary summary,
            String schemaStatus,
            String schemaLastError
    ) {
    }

    private record ActiveEndpointSource(UUID endpointId, String hookmendSourceId) {
    }

    private record EndpointRow(UUID id, String hookmendSourceId, String hookmendSlug, boolean active) {
    }

    private record RotateEndpointRow(UUID id, String hookmendSlug, boolean active) {
    }

    public record BackfillResult(int sourcesProcessed, int created, int alreadyExists, int failed) {
    }

    public record WebhookEndpointResponse(
            UUID id,
            String url,
            boolean active,
            String hookmendSlug,
            String schemaStatus,
            String schemaLastError,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record WebhookEndpointCreatedResponse(
            UUID id,
            String url,
            boolean active,
            String hookmendSlug,
            String schemaStatus,
            String schemaLastError,
            Instant createdAt,
            Instant updatedAt,
            String outgoingSecret
    ) {
    }

    public record RotateSecretResponse(
            UUID id,
            String hookmendSlug,
            String outgoingSecret,
            Instant rotatedAt
    ) {
    }

    public record RegistrationResult(int status, String bodyJson, boolean replayed) {
    }
}
