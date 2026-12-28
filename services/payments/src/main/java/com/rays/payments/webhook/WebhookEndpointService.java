package com.rays.payments.webhook;

import com.rays.payments.api.IdempotencyHelper;
import com.rays.payments.common.ApiException;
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
 * and keeps hookmend sources synchronized idempotently.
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
    private final Clock clock = Clock.systemUTC();

    public WebhookEndpointService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            IdempotencyHelper idempotencyHelper,
            HookmendClient hookmendClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.idempotencyHelper = idempotencyHelper;
        this.hookmendClient = hookmendClient;
    }

    /**
     * Saves the webhook endpoint inside a DB transaction, then provisions Hookmend draft-07
     * schemas OUTSIDE any transaction so no pooled DB connection is held during schema HTTP calls.
     * Schema provisioning failures never roll back or lose the endpoint; status is recorded and
     * surfaced for retry via {@link #backfillSchemas()}.
     */
    public RegistrationResult registerEndpoint(UUID merchantId, String idempotencyKey, String validatedUrl) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/webhook-endpoints");
        canonical.put("url", validatedUrl);
        String requestHash = idempotencyHelper.hashCanonical(canonical);

        SaveOutcome saved = transactionTemplate.execute(status -> {
            IdempotencyHelper.Reservation reservation =
                    idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now);
            if (reservation.isReplay()) {
                return new SaveOutcome(
                        null, null, null,
                        new RegistrationResult(reservation.replay().status(), reservation.replay().bodyJson(), true)
                );
            }

            // Sync source with Hookmend first; if unreachable, throws 503 and rolls back tx (nothing stored).
            HookmendClient.HookmendSource source = hookmendClient.upsertMerchantSource(merchantId, validatedUrl);

            jdbcTemplate.update(
                    """
                    UPDATE webhook_endpoints
                    SET active = FALSE, updated_at = ?
                    WHERE merchant_id = ? AND active = TRUE
                    """,
                    Timestamp.from(now),
                    merchantId
            );

            UUID id = UUID.randomUUID();
            jdbcTemplate.update(
                    """
                    INSERT INTO webhook_endpoints (
                        id, merchant_id, url, hookmend_source_id, hookmend_slug,
                        active, schema_status, schema_last_error, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, TRUE, ?, NULL, ?, ?)
                    """,
                    id,
                    merchantId,
                    validatedUrl,
                    source.id(),
                    source.slug(),
                    SCHEMA_STATUS_PENDING,
                    Timestamp.from(now),
                    Timestamp.from(now)
            );

            WebhookEndpointResponse initialResponse = new WebhookEndpointResponse(
                    id, validatedUrl, true, source.slug(), SCHEMA_STATUS_PENDING, null, now, now);
            String initialJson = objectMapper.writeValueAsString(initialResponse);
            idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.CREATED.value(), initialJson);

            return new SaveOutcome(id, source, reservation.keyRowId(), null);
        });

        if (saved == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Failed to register webhook endpoint");
        }
        if (saved.replayResult() != null) {
            return saved.replayResult();
        }

        // Provision schemas strictly outside any database transaction.
        ProvisionOutcome provisioned = provisionAndRecordSchemas(saved.endpointId(), saved.source().id());
        WebhookEndpointResponse storedResponse = new WebhookEndpointResponse(
                saved.endpointId(),
                validatedUrl,
                true,
                saved.source().slug(),
                provisioned.schemaStatus(),
                provisioned.schemaLastError(),
                now,
                now
        );
        // Never persist outgoingSecret in idempotency_keys; replays must not return the secret.
        String storedJson = objectMapper.writeValueAsString(storedResponse);
        idempotencyHelper.storeResponse(saved.idempotencyKeyRowId(), HttpStatus.CREATED.value(), storedJson);

        String outgoingSecret = saved.source().outgoingSecret();
        if (outgoingSecret != null && !outgoingSecret.isBlank()) {
            WebhookEndpointCreatedResponse createdResponse = new WebhookEndpointCreatedResponse(
                    saved.endpointId(),
                    validatedUrl,
                    true,
                    saved.source().slug(),
                    provisioned.schemaStatus(),
                    provisioned.schemaLastError(),
                    now,
                    now,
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

    @Transactional
    public void deleteEndpoint(UUID merchantId, UUID endpointId) {
        List<EndpointRow> rows = jdbcTemplate.query(
                """
                SELECT id, hookmend_source_id, active
                FROM webhook_endpoints
                WHERE id = ? AND merchant_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new EndpointRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("hookmend_source_id"),
                        rs.getBoolean("active")
                ),
                endpointId,
                merchantId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Webhook endpoint not found");
        }
        EndpointRow row = rows.getFirst();
        if (row.active()) {
            hookmendClient.deactivateSource(row.hookmendSourceId());
            jdbcTemplate.update(
                    "UPDATE webhook_endpoints SET active = FALSE, updated_at = ? WHERE id = ?",
                    Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)),
                    endpointId
            );
        }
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

    private ProvisionOutcome provisionAndRecordSchemas(UUID endpointId, String sourceId) {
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

    private record SaveOutcome(
            UUID endpointId,
            HookmendClient.HookmendSource source,
            UUID idempotencyKeyRowId,
            RegistrationResult replayResult
    ) {
    }

    private record ProvisionOutcome(
            HookmendClient.SchemaProvisionSummary summary,
            String schemaStatus,
            String schemaLastError
    ) {
    }

    private record ActiveEndpointSource(UUID endpointId, String hookmendSourceId) {
    }

    private record EndpointRow(UUID id, String hookmendSourceId, boolean active) {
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
