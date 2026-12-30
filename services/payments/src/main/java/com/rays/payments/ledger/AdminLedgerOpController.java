package com.rays.payments.ledger;

import com.rays.payments.merchant.AdminAuditLogService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Admin endpoints to inspect, retry, and close {@code NEEDS_REVIEW} ledger operations.
 * Protected by {@code X-Admin-Token} via {@code AdminTokenFilter}.
 */
@RestController
@RequestMapping("/v1/admin/ledger-ops")
public class AdminLedgerOpController {

    private final LedgerOpService ledgerOpService;
    private final AdminAuditLogService auditLogService;

    public AdminLedgerOpController(LedgerOpService ledgerOpService, AdminAuditLogService auditLogService) {
        this.ledgerOpService = ledgerOpService;
        this.auditLogService = auditLogService;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, List<LedgerOpService.AdminLedgerOpView>> list(
            @RequestParam(defaultValue = LedgerOpService.STATUS_NEEDS_REVIEW) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return Map.of("data", ledgerOpService.listOps(status, limit));
    }

    @PostMapping(value = "/{id}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    public LedgerOpService.AdminLedgerOpView retry(@PathVariable UUID id) {
        LedgerOpService.AdminLedgerOpView updated = ledgerOpService.retryNeedsReviewOp(id);
        auditLogService.record(
                "admin",
                "ledger_op.retried",
                "ledger_op",
                id.toString(),
                Map.of(
                        "paymentId", updated.paymentId().toString(),
                        "opType", updated.opType()
                )
        );
        return updated;
    }

    @PostMapping(value = "/{id}/close", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public LedgerOpService.AdminLedgerOpView close(
            @PathVariable UUID id,
            @RequestBody CloseLedgerOpRequest body) {
        return ledgerOpService.closeNeedsReviewOp(id, body == null ? null : body.reason(), "admin");
    }

    public record CloseLedgerOpRequest(String reason) {
    }
}
