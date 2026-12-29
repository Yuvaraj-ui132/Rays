package com.rays.payments.webhook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically reconciles pending {@code webhook_sync_ops} rows after crashes or transient failures.
 */
@Component
@ConditionalOnProperty(name = "payments.webhook-sync.enabled", havingValue = "true", matchIfMissing = true)
public class WebhookSyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(WebhookSyncScheduler.class);

    private final WebhookSyncReconciler reconciler;

    public WebhookSyncScheduler(WebhookSyncReconciler reconciler) {
        this.reconciler = reconciler;
    }

    @Scheduled(fixedDelayString = "${payments.webhook-sync.interval-ms:1000}")
    public void tick() {
        try {
            reconciler.reconcileOnce();
        } catch (RuntimeException ex) {
            log.warn("Webhook sync tick failed type={}", ex.getClass().getSimpleName());
        }
    }
}
