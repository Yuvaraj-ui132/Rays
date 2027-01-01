package com.rays.payments.merchant;

import com.rays.payments.auth.ApiKeyGenerator;
import com.rays.payments.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AdminMerchantService {

    private final MerchantRepository merchantRepository;
    private final ApiKeyRepository apiKeyRepository;
    private final ApiKeyGenerator apiKeyGenerator;
    private final JdbcTemplate jdbcTemplate;
    private final AdminAuditLogService auditLogService;
    private final Clock clock = Clock.systemUTC();

    public AdminMerchantService(
            MerchantRepository merchantRepository,
            ApiKeyRepository apiKeyRepository,
            ApiKeyGenerator apiKeyGenerator,
            JdbcTemplate jdbcTemplate,
            AdminAuditLogService auditLogService) {
        this.merchantRepository = merchantRepository;
        this.apiKeyRepository = apiKeyRepository;
        this.apiKeyGenerator = apiKeyGenerator;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogService = auditLogService;
    }

    @Transactional(readOnly = true)
    public List<MerchantSummary> listMerchants() {
        return jdbcTemplate.query(
                """
                SELECT m.id, m.name, m.display_name, m.disabled_at, m.created_at,
                       (SELECT k.key_prefix
                        FROM api_keys k
                        WHERE k.merchant_id = m.id AND k.revoked_at IS NULL
                        ORDER BY k.created_at DESC
                        LIMIT 1) AS active_key_prefix
                FROM merchants m
                ORDER BY m.created_at DESC, m.id DESC
                """,
                (rs, rowNum) -> {
                    Timestamp disabledTs = rs.getTimestamp("disabled_at");
                    Instant disabledAt = disabledTs == null ? null : disabledTs.toInstant();
                    String name = rs.getString("name");
                    String displayName = rs.getString("display_name");
                    return new MerchantSummary(
                            rs.getObject("id", UUID.class),
                            name,
                            displayName != null && !displayName.isBlank() ? displayName : name,
                            disabledAt == null ? "active" : "disabled",
                            disabledAt,
                            rs.getString("active_key_prefix"),
                            rs.getTimestamp("created_at").toInstant()
                    );
                }
        );
    }

    @Transactional
    public AdminCreateMerchantResponse createMerchant(String name, String displayName) {
        Instant now = Instant.now(clock);
        MerchantEntity entity = new MerchantEntity(name.trim(), now);
        if (displayName != null && !displayName.isBlank()) {
            entity.setDisplayName(displayName.trim());
        }
        MerchantEntity merchant = merchantRepository.save(entity);
        ApiKeyGenerator.GeneratedApiKey generated = apiKeyGenerator.generate();
        apiKeyRepository.save(new ApiKeyEntity(
                merchant.getId(),
                generated.keyPrefix(),
                generated.keyHash(),
                now
        ));
        String resolvedDisplay = merchant.getDisplayName() != null ? merchant.getDisplayName() : merchant.getName();
        auditLogService.record(
                "admin",
                "merchant.created",
                "merchant",
                merchant.getId().toString(),
                Map.of("name", merchant.getName(), "displayName", resolvedDisplay, "keyPrefix", generated.keyPrefix())
        );
        return new AdminCreateMerchantResponse(
                merchant.getId(),
                merchant.getName(),
                resolvedDisplay,
                generated.plaintextKey(),
                generated.keyPrefix(),
                "active",
                merchant.getCreatedAt()
        );
    }

    @Transactional
    public RotateKeyResponse rotateKey(UUID merchantId) {
        MerchantEntity merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Merchant not found"));
        Instant now = Instant.now(clock);
        jdbcTemplate.update(
                "UPDATE api_keys SET revoked_at = ? WHERE merchant_id = ? AND revoked_at IS NULL",
                Timestamp.from(now),
                merchantId
        );
        ApiKeyGenerator.GeneratedApiKey generated = apiKeyGenerator.generate();
        apiKeyRepository.save(new ApiKeyEntity(
                merchant.getId(),
                generated.keyPrefix(),
                generated.keyHash(),
                now
        ));
        auditLogService.record(
                "admin",
                "merchant.key_rotated",
                "merchant",
                merchant.getId().toString(),
                Map.of("keyPrefix", generated.keyPrefix())
        );
        return new RotateKeyResponse(
                merchant.getId(),
                generated.plaintextKey(),
                generated.keyPrefix(),
                now
        );
    }

    @Transactional
    public MerchantStatusResponse disableMerchant(UUID merchantId) {
        MerchantEntity merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Merchant not found"));
        Instant now = Instant.now(clock);
        if (merchant.getDisabledAt() == null) {
            merchant.setDisabledAt(now);
            merchantRepository.save(merchant);
        }
        jdbcTemplate.update(
                "UPDATE merchant_sessions SET revoked_at = ? WHERE merchant_id = ? AND revoked_at IS NULL",
                Timestamp.from(now),
                merchantId
        );
        auditLogService.record("admin", "merchant.disabled", "merchant", merchant.getId().toString(), Map.of());
        return new MerchantStatusResponse(merchant.getId(), "disabled", merchant.getDisabledAt());
    }

    @Transactional
    public MerchantStatusResponse enableMerchant(UUID merchantId) {
        MerchantEntity merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Merchant not found"));
        if (merchant.getDisabledAt() != null) {
            merchant.setDisabledAt(null);
            merchantRepository.save(merchant);
        }
        auditLogService.record("admin", "merchant.enabled", "merchant", merchant.getId().toString(), Map.of());
        return new MerchantStatusResponse(merchant.getId(), "active", null);
    }

    public record MerchantSummary(
            UUID id,
            String name,
            String displayName,
            String status,
            Instant disabledAt,
            String activeKeyPrefix,
            Instant createdAt
    ) {
    }

    public record AdminCreateMerchantResponse(
            UUID merchantId,
            String name,
            String displayName,
            String apiKey,
            String keyPrefix,
            String status,
            Instant createdAt
    ) {
    }

    public record RotateKeyResponse(
            UUID merchantId,
            String apiKey,
            String keyPrefix,
            Instant rotatedAt
    ) {
    }

    public record MerchantStatusResponse(
            UUID merchantId,
            String status,
            Instant disabledAt
    ) {
    }
}
