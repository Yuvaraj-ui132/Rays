package com.rayspay.payments.merchant;

import com.rayspay.payments.auth.ApiKeyGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

/**
 * Bootstraps merchants and generates one-time test-mode API keys stored only as SHA-256 hashes.
 */
@Service
public class MerchantBootstrapService {

    private static final Logger log = LoggerFactory.getLogger(MerchantBootstrapService.class);

    private final MerchantRepository merchantRepository;
    private final ApiKeyRepository apiKeyRepository;
    private final ApiKeyGenerator apiKeyGenerator;
    private final AdminAuditLogService auditLogService;
    private final Clock clock = Clock.systemUTC();

    public MerchantBootstrapService(
            MerchantRepository merchantRepository,
            ApiKeyRepository apiKeyRepository,
            ApiKeyGenerator apiKeyGenerator,
            AdminAuditLogService auditLogService) {
        this.merchantRepository = merchantRepository;
        this.apiKeyRepository = apiKeyRepository;
        this.apiKeyGenerator = apiKeyGenerator;
        this.auditLogService = auditLogService;
    }

    @Transactional
    public CreateMerchantResponse createMerchant(String name) {
        Instant now = Instant.now(clock);
        MerchantEntity merchant = merchantRepository.save(new MerchantEntity(name.trim(), now));
        ApiKeyGenerator.GeneratedApiKey generated = apiKeyGenerator.generate();

        apiKeyRepository.save(new ApiKeyEntity(
                merchant.getId(),
                generated.keyPrefix(),
                generated.keyHash(),
                now
        ));

        auditLogService.record(
                "admin",
                "merchant.created",
                "merchant",
                merchant.getId().toString(),
                Map.of("name", merchant.getName(), "displayName", merchant.getName(), "keyPrefix", generated.keyPrefix())
        );

        log.info("Bootstrapped merchantId={}", merchant.getId());

        return new CreateMerchantResponse(
                merchant.getId(),
                merchant.getName(),
                generated.plaintextKey(),
                generated.keyPrefix(),
                merchant.getCreatedAt()
        );
    }
}
