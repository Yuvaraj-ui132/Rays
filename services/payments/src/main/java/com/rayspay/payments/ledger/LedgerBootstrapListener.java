package com.rayspay.payments.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Ensures global LedgerGuard accounts exist once the application is ready.
 */
@Component
@ConditionalOnProperty(name = "payments.ledger.bootstrap-on-startup", havingValue = "true", matchIfMissing = true)
public class LedgerBootstrapListener {

    private static final Logger log = LoggerFactory.getLogger(LedgerBootstrapListener.class);

    private final LedgerAccountManager ledgerAccountManager;

    public LedgerBootstrapListener(LedgerAccountManager ledgerAccountManager) {
        this.ledgerAccountManager = ledgerAccountManager;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        LedgerAccountManager.GlobalAccounts accounts = ledgerAccountManager.getOrEnsureGlobalAccounts();
        log.info("Verified global ledger accounts clearingId={} feesId={}",
                accounts.clearingAccountId(), accounts.feesAccountId());
    }
}
