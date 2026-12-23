package com.rayspay.payments.merchant;

import com.rayspay.payments.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/v1/admin/audit")
public class AdminAuditController {

    private final AdminAuditLogService auditLogService;

    public AdminAuditController(AdminAuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public List<AdminAuditLogService.AuditEntry> list(
            @RequestParam(value = "limit", required = false) String limitParam,
            @RequestParam(value = "before", required = false) String beforeParam) {
        int limit = 50;
        if (limitParam != null && !limitParam.isBlank()) {
            try {
                limit = Integer.parseInt(limitParam.trim());
            } catch (NumberFormatException ex) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit must be an integer");
            }
            if (limit < 1 || limit > 200) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit must be between 1 and 200");
            }
        }
        Long before = null;
        if (beforeParam != null && !beforeParam.isBlank()) {
            try {
                before = Long.parseLong(beforeParam.trim());
            } catch (NumberFormatException ex) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "before must be an integer id");
            }
            if (before < 1) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "before must be positive");
            }
        }
        return auditLogService.list(limit, before);
    }

    @GetMapping(value = "/verify", produces = MediaType.APPLICATION_JSON_VALUE)
    public AdminAuditLogService.VerifyResult verify() {
        return auditLogService.verifyChain();
    }
}
