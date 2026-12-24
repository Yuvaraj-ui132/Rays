package com.rayspay.payments.webhook;

import com.rayspay.payments.merchant.AdminAuditLogService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Admin endpoint to backfill draft-07 payment event schemas on Hookmend for existing active merchant sources.
 * Protected by {@code X-Admin-Token} via {@code AdminTokenFilter}.
 */
@RestController
@RequestMapping("/v1/admin/webhooks")
public class AdminWebhookSchemaController {

    private final WebhookEndpointService webhookEndpointService;
    private final AdminAuditLogService auditLogService;

    public AdminWebhookSchemaController(
            WebhookEndpointService webhookEndpointService,
            AdminAuditLogService auditLogService) {
        this.webhookEndpointService = webhookEndpointService;
        this.auditLogService = auditLogService;
    }

    @PostMapping(value = "/backfill-schemas", produces = MediaType.APPLICATION_JSON_VALUE)
    public WebhookEndpointService.BackfillResult backfillSchemas() {
        WebhookEndpointService.BackfillResult result = webhookEndpointService.backfillSchemas();
        auditLogService.record(
                "admin",
                "webhook.schemas_backfilled",
                "webhook_schemas",
                null,
                Map.of(
                        "sourcesProcessed", result.sourcesProcessed(),
                        "created", result.created(),
                        "alreadyExists", result.alreadyExists(),
                        "failed", result.failed()
                )
        );
        return result;
    }
}
