package com.rays.payments.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically processes pending {@code ledger_ops} rows (auto-capture, recovery, and retries).
 */
@Component
@ConditionalOnProperty(name = "payments.ledger-ops.enabled", havingValue = "true", matchIfMissing = true)
public class LedgerOpScheduler {

    private static final Logger log = LoggerFactory.getLogger(LedgerOpScheduler.class);

    private final LedgerOpWorker worker;

    public LedgerOpScheduler(LedgerOpWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${payments.ledger-ops.interval-ms:1000}")
    public void tick() {
        try {
            worker.processPendingOnce();
        } catch (RuntimeException ex) {
            log.warn("Ledger op tick failed type={}", ex.getClass().getSimpleName());
        }
    }
}
