package com.rayspay.payments.merchant;

import com.rayspay.payments.auth.ApiKeyGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Concurrency-safe, append-only SHA-256 hash-chained admin audit log.
 * Uses {@code pg_advisory_xact_lock} to serialize chain appends cleanly.
 */
@Service
public class AdminAuditLogService {

    public static final String GENESIS_HASH = "0".repeat(64);
    private static final int VERIFY_BATCH_SIZE = 500;
    private static final long ADVISORY_LOCK_KEY = 7279202601L;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock = Clock.systemUTC();

    public AdminAuditLogService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void record(String actor, String action, String targetType, String targetId, Map<String, Object> details) {
        appendRow(actor, action, targetType, targetId, details);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIsolated(String actor, String action, String targetType, String targetId, Map<String, Object> details) {
        appendRow(actor, action, targetType, targetId, details);
    }

    private void appendRow(String actor, String action, String targetType, String targetId, Map<String, Object> details) {
        jdbcTemplate.execute("SELECT pg_advisory_xact_lock(" + ADVISORY_LOCK_KEY + ")");

        List<String> prevRows = jdbcTemplate.query(
                "SELECT row_hash FROM admin_audit_log ORDER BY id DESC LIMIT 1",
                (rs, rowNum) -> rs.getString("row_hash").trim()
        );
        String prevHash = prevRows.isEmpty() ? GENESIS_HASH : prevRows.getFirst();

        Instant at = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> sortedDetails = new TreeMap<>();
        if (details != null) {
            sortedDetails.putAll(details);
        }
        String detailsJson = objectMapper.writeValueAsString(sortedDetails);
        String rowHash = computeRowHash(prevHash, at, actor, action, targetType, targetId, detailsJson);

        jdbcTemplate.update(
                """
                INSERT INTO admin_audit_log (at, actor, action, target_type, target_id, details, prev_hash, row_hash)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """,
                Timestamp.from(at),
                actor,
                action,
                targetType,
                targetId,
                detailsJson,
                prevHash,
                rowHash
        );
    }

    @Transactional(readOnly = true)
    public List<AuditEntry> list(int limit, Long beforeId) {
        int clamped = Math.min(Math.max(limit, 1), 200);
        String sql;
        Object[] params;
        if (beforeId != null) {
            sql = """
                  SELECT id, at, actor, action, target_type, target_id, details::text AS details_text, prev_hash, row_hash
                  FROM admin_audit_log
                  WHERE id < ?
                  ORDER BY id DESC
                  LIMIT ?
                  """;
            params = new Object[]{beforeId, clamped};
        } else {
            sql = """
                  SELECT id, at, actor, action, target_type, target_id, details::text AS details_text, prev_hash, row_hash
                  FROM admin_audit_log
                  ORDER BY id DESC
                  LIMIT ?
                  """;
            params = new Object[]{clamped};
        }
        return jdbcTemplate.query(sql, (rs, rowNum) -> new AuditEntry(
                rs.getLong("id"),
                rs.getTimestamp("at").toInstant(),
                rs.getString("actor"),
                rs.getString("action"),
                rs.getString("target_type"),
                rs.getString("target_id"),
                readJsonMap(rs.getString("details_text")),
                rs.getString("prev_hash").trim(),
                rs.getString("row_hash").trim()
        ), params);
    }

    @Transactional(readOnly = true)
    public VerifyResult verifyChain() {
        String expectedPrev = GENESIS_HASH;
        long lastId = 0L;
        int totalCount = 0;

        while (true) {
            List<RawAuditRow> batch = jdbcTemplate.query(
                    """
                    SELECT id, at, actor, action, target_type, target_id, details::text AS details_text, prev_hash, row_hash
                    FROM admin_audit_log
                    WHERE id > ?
                    ORDER BY id ASC
                    LIMIT ?
                    """,
                    (rs, rowNum) -> new RawAuditRow(
                            rs.getLong("id"),
                            rs.getTimestamp("at").toInstant().truncatedTo(ChronoUnit.MICROS),
                            rs.getString("actor"),
                            rs.getString("action"),
                            rs.getString("target_type"),
                            rs.getString("target_id"),
                            rs.getString("details_text"),
                            rs.getString("prev_hash").trim(),
                            rs.getString("row_hash").trim()
                    ),
                    lastId,
                    VERIFY_BATCH_SIZE
            );
            if (batch.isEmpty()) {
                break;
            }
            for (RawAuditRow row : batch) {
                totalCount++;
                if (!expectedPrev.equals(row.prevHash())) {
                    return new VerifyResult(false, row.id(), totalCount);
                }
                String canonicalDetails = canonicalizeJson(row.detailsText());
                String recomputed = computeRowHash(
                        row.prevHash(), row.at(), row.actor(), row.action(),
                        row.targetType(), row.targetId(), canonicalDetails);
                if (!recomputed.equals(row.rowHash())) {
                    return new VerifyResult(false, row.id(), totalCount);
                }
                expectedPrev = row.rowHash();
                lastId = row.id();
            }
            if (batch.size() < VERIFY_BATCH_SIZE) {
                break;
            }
        }
        return new VerifyResult(true, null, totalCount);
    }

    private String computeRowHash(
            String prevHash,
            Instant at,
            String actor,
            String action,
            String targetType,
            String targetId,
            String canonicalDetailsJson) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("action", action);
        canonical.put("actor", actor);
        canonical.put("at", at.truncatedTo(ChronoUnit.MICROS).toString());
        canonical.put("details", canonicalDetailsJson);
        canonical.put("target_id", targetId);
        canonical.put("target_type", targetType);
        return ApiKeyGenerator.sha256Hex(prevHash + objectMapper.writeValueAsString(canonical));
    }

    private String canonicalizeJson(String rawJson) {
        JsonNode node = objectMapper.readTree(rawJson == null || rawJson.isBlank() ? "{}" : rawJson);
        return objectMapper.writeValueAsString(sortNode(node));
    }

    private Object sortNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> sorted = new TreeMap<>();
            for (var entry : node.properties()) {
                sorted.put(entry.getKey(), sortNode(entry.getValue()));
            }
            return sorted;
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode item : node) {
                list.add(sortNode(item));
            }
            return list;
        }
        if (node.isString()) {
            return node.asString();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.longValue();
        }
        return node.doubleValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJsonMap(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Map.of();
        }
        Object obj = sortNode(objectMapper.readTree(rawJson));
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    public record AuditEntry(
            long id,
            Instant at,
            String actor,
            String action,
            String targetType,
            String targetId,
            Map<String, Object> details,
            String prevHash,
            String rowHash
    ) {
    }

    public record VerifyResult(boolean ok, Long firstBrokenId, int count) {
    }

    private record RawAuditRow(
            long id,
            Instant at,
            String actor,
            String action,
            String targetType,
            String targetId,
            String detailsText,
            String prevHash,
            String rowHash
    ) {
    }
}
