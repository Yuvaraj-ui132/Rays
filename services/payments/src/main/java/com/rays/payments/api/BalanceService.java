package com.rays.payments.api;

import com.rays.payments.common.ApiException;
import com.rays.payments.ledger.LedgerClient;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads only the authenticated merchant's payable balance from LedgerGuard.
 * Intentionally avoids holding a database transaction across the outbound HTTP call.
 */
@Service
public class BalanceService {

    private static final String DEFAULT_CURRENCY = "INR";

    private final JdbcTemplate jdbcTemplate;
    private final LedgerClient ledgerClient;
    private final Clock clock = Clock.systemUTC();

    public BalanceService(JdbcTemplate jdbcTemplate, LedgerClient ledgerClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.ledgerClient = ledgerClient;
    }

    public BalanceResponse getMerchantBalance(UUID merchantId) {
        List<Optional<UUID>> rows = jdbcTemplate.query(
                "SELECT ledger_account_id FROM merchants WHERE id = ?",
                (rs, rowNum) -> Optional.ofNullable(rs.getObject("ledger_account_id", UUID.class)),
                merchantId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Merchant not found");
        }

        Instant asOf = Instant.now(clock);
        Optional<UUID> ledgerAccountId = rows.getFirst();
        if (ledgerAccountId.isEmpty()) {
            return new BalanceResponse(0L, DEFAULT_CURRENCY, asOf);
        }

        LedgerClient.LedgerAccount account = ledgerClient.getAccount(ledgerAccountId.get());
        return new BalanceResponse(account.balancePaise(), account.currency(), asOf);
    }
}
