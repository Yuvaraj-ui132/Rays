package com.rays.payments.ledger;

import com.rays.payments.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * Idempotently provisions and caches LedgerGuard account IDs for global clearing/fees and each merchant.
 */
@Service
public class LedgerAccountManager {

    public static final String CLEARING_PURPOSE = "CUSTOMER_CLEARING";
    public static final String CLEARING_CODE = "RAYSPAY-CLEARING";
    public static final String FEES_PURPOSE = "PLATFORM_FEES";
    public static final String FEES_CODE = "RAYSPAY-FEES";

    private final JdbcTemplate jdbcTemplate;
    private final LedgerClient ledgerClient;

    public LedgerAccountManager(JdbcTemplate jdbcTemplate, LedgerClient ledgerClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.ledgerClient = ledgerClient;
    }

    public void ensureGlobalAccounts() {
        ensureGlobalAccount(CLEARING_PURPOSE, CLEARING_CODE, "Rayspay Customer Clearing", "ASSET");
        ensureGlobalAccount(FEES_PURPOSE, FEES_CODE, "Rayspay Platform Fees", "REVENUE");
    }

    public GlobalAccounts getOrEnsureGlobalAccounts() {
        UUID clearing = ensureGlobalAccount(CLEARING_PURPOSE, CLEARING_CODE, "Rayspay Customer Clearing", "ASSET");
        UUID fees = ensureGlobalAccount(FEES_PURPOSE, FEES_CODE, "Rayspay Platform Fees", "REVENUE");
        return new GlobalAccounts(clearing, fees);
    }

    public UUID ensureGlobalAccount(String purpose, String code, String name, String accountType) {
        List<UUID> existing = jdbcTemplate.query(
                "SELECT ledger_account_id FROM ledger_accounts WHERE purpose = ?",
                (rs, rowNum) -> rs.getObject("ledger_account_id", UUID.class),
                purpose
        );
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }

        UUID ledgerId = ensureRemoteAccount(code, name, accountType);
        jdbcTemplate.update(
                """
                INSERT INTO ledger_accounts (purpose, account_code, ledger_account_id, account_type, currency)
                VALUES (?, ?, ?, ?, 'INR')
                ON CONFLICT (purpose) DO NOTHING
                """,
                purpose, code, ledgerId, accountType
        );
        return jdbcTemplate.queryForObject(
                "SELECT ledger_account_id FROM ledger_accounts WHERE purpose = ?",
                UUID.class,
                purpose
        );
    }

    public UUID ensureMerchantAccount(UUID merchantId) {
        List<UUID> existing = jdbcTemplate.query(
                "SELECT ledger_account_id FROM merchants WHERE id = ?",
                (rs, rowNum) -> rs.getObject("ledger_account_id", UUID.class),
                merchantId
        );
        if (existing.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Merchant not found");
        }
        if (existing.getFirst() != null) {
            return existing.getFirst();
        }

        String code = merchantAccountCode(merchantId);
        UUID ledgerId = ensureRemoteAccount(code, "Merchant Payable " + merchantId, "LIABILITY");
        jdbcTemplate.update(
                "UPDATE merchants SET ledger_account_id = ? WHERE id = ? AND ledger_account_id IS NULL",
                ledgerId, merchantId
        );
        return jdbcTemplate.queryForObject(
                "SELECT ledger_account_id FROM merchants WHERE id = ?",
                UUID.class,
                merchantId
        );
    }

    public static String merchantAccountCode(UUID merchantId) {
        return "RAYSPAY-MERCHANT-" + merchantId;
    }

    private UUID ensureRemoteAccount(String code, String name, String accountType) {
        try {
            return ledgerClient.createAccount(code, name, accountType, "INR").id();
        } catch (LedgerClient.LedgerConflictException ex) {
            return ledgerClient.findAccountByCode(code)
                    .map(LedgerClient.LedgerAccount::id)
                    .orElseThrow(() -> new LedgerClient.LedgerCallException(
                            HttpStatus.BAD_GATEWAY,
                            "PAYMENT_LEDGER_REJECTED",
                            "Ledger account conflict could not be resolved",
                            false,
                            true,
                            409,
                            null,
                            "account_409_unresolved"
                    ));
        }
    }

    public record GlobalAccounts(UUID clearingAccountId, UUID feesAccountId) {
    }
}
