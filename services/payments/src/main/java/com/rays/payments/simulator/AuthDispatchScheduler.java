package com.rays.payments.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically retries pending {@code auth_dispatch_requests} rows after crashes or transient failures.
 */
@Component
@ConditionalOnProperty(name = "payments.auth-dispatch.enabled", havingValue = "true", matchIfMissing = true)
public class AuthDispatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(AuthDispatchScheduler.class);

    private final AuthDispatchWorker worker;

    public AuthDispatchScheduler(AuthDispatchWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${payments.auth-dispatch.interval-ms:1000}")
    public void tick() {
        try {
            worker.dispatchPendingOnce();
        } catch (RuntimeException ex) {
            log.warn("Auth dispatch tick failed type={}", ex.getClass().getSimpleName());
        }
    }
}
