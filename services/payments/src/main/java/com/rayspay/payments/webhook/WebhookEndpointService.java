package com.rayspay.payments.webhook;

import com.rayspay.payments.api.IdempotencyHelper;
import com.rayspay.payments.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final IdempotencyHelper idempotencyHelper;
    private final HookmendClient hookmendClient;
    private final Clock clock = Clock.systemUTC();

    public WebhookEndpointService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            IdempotencyHelper idempotencyHelper,
            HookmendClient hookmendClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.idempotencyHelper = idempotencyHelper;
        this.hookmendClient = hookmendClient;
    }

    @Transactional
    public RegistrationResult registerEndpoint(UUID merchantId, String idempotencyKey, String validatedUrl) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("method", "POST");
        canonical.put("path", "/v1/webhook-endpoints");
        canonical.put("url", validatedUrl);
        String requestHash = idempotencyHelper.hashCanonical(canonical);

        IdempotencyHelper.Reservation reservation =
                idempotencyHelper.reserveOrReplay(merchantId, idempotencyKey, requestHash, now);
        if (reservation.isReplay()) {
            return new RegistrationResult(
                    reservation.replay().status(), reservation.replay().bodyJson(), true);
        }

        // Sync with hookmend first; if unreachable, throws 503 and rolls back tx (nothing stored).
        HookmendClient.HookmendSource source = hookmendClient.upsertMerchantSource(merchantId, validatedUrl);

        // Provision draft-07 event schemas idempotently; failures do not lose the source.
        HookmendClient.SchemaProvisionSummary schemaSummary = hookmendClient.provisionAllSchemas(source.id());
        if (schemaSummary.failed() > 0) {
            log.warn(
                    "Hookmend schema provisioning incomplete sourceId={} created={} existing={} failed={}",
                    source.id(), schemaSummary.created(), schemaSummary.alreadyExists(), schemaSummary.failed()
            );
        }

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
                INSERT INTO webhook_endpoints (id, merchant_id, url, hookmend_source_id, hookmend_slug, active, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, TRUE, ?, ?)
                """,
                id,
                merchantId,
                validatedUrl,
                source.id(),
                source.slug(),
                Timestamp.from(now),
                Timestamp.from(now)
        );

        WebhookEndpointResponse response = new WebhookEndpointResponse(
                id, validatedUrl, true, source.slug(), now, now);
        String responseJson = objectMapper.writeValueAsString(response);
        idempotencyHelper.storeResponse(reservation.keyRowId(), HttpStatus.CREATED.value(), responseJson);

        return new RegistrationResult(HttpStatus.CREATED.value(), responseJson, false);
    }

    @Transactional(readOnly = true)
    public List<WebhookEndpointResponse> listEndpoints(UUID merchantId) {
        return jdbcTemplate.query(
                """
                SELECT id, url, active, hookmend_slug, created_at, updated_at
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
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    /**
     * Backfills draft-07 event schemas on Hookmend for every active merchant source.
     * Safe to run repeatedly because {@code 409 SCHEMA_EXISTS} is treated as success.
     */
    public BackfillResult backfillSchemas() {
        List<String> sourceIds = jdbcTemplate.query(
                "SELECT DISTINCT hookmend_source_id FROM webhook_endpoints WHERE active = TRUE ORDER BY hookmend_source_id ASC",
                (rs, rowNum) -> rs.getString("hookmend_source_id")
        );
        int created = 0;
        int alreadyExists = 0;
        int failed = 0;
        for (String sourceId : sourceIds) {
            HookmendClient.SchemaProvisionSummary summary = hookmendClient.provisionAllSchemas(sourceId);
            created += summary.created();
            alreadyExists += summary.alreadyExists();
            failed += summary.failed();
            if (summary.failed() > 0) {
                log.warn(
                        "Hookmend schema backfill incomplete sourceId={} created={} existing={} failed={}",
                        sourceId, summary.created(), summary.alreadyExists(), summary.failed()
                );
            }
        }
        return new BackfillResult(sourceIds.size(), created, alreadyExists, failed);
    }

    private record EndpointRow(UUID id, String hookmendSourceId, boolean active) {
    }

    public record BackfillResult(int sourcesProcessed, int created, int alreadyExists, int failed) {
    }

    public record WebhookEndpointResponse(
            UUID id,
            String url,
            boolean active,
            String hookmendSlug,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record RegistrationResult(int status, String bodyJson, boolean replayed) {
    }
}
