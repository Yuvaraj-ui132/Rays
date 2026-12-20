package com.rayspay.payments.webhook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically invokes {@link OutboxRelay#relayOnce()} in the background.
 */
@Component
@ConditionalOnProperty(name = "payments.outbox-relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxRelay outboxRelay;

    public OutboxRelayScheduler(OutboxRelay outboxRelay) {
        this.outboxRelay = outboxRelay;
    }

    @Scheduled(fixedDelayString = "${payments.outbox-relay.interval-ms:500}")
    public void tick() {
        try {
            outboxRelay.relayOnce();
        } catch (RuntimeException ex) {
            log.warn("Outbox relay tick failed type={}", ex.getClass().getSimpleName());
        }
    }
}
