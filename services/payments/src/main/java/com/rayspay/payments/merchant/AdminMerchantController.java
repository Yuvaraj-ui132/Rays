package com.rayspay.payments.merchant;

import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.common.RealCardDataGuard;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/v1/admin/merchants")
public class AdminMerchantController {

    private static final Set<String> CREATE_FIELDS = Set.of("name", "displayName");

    private final AdminMerchantService service;

    public AdminMerchantController(AdminMerchantService service) {
        this.service = service;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public List<AdminMerchantService.MerchantSummary> list() {
        return service.listMerchants();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AdminMerchantService.AdminCreateMerchantResponse> create(@RequestBody JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body must be a JSON object");
        }
        RealCardDataGuard.assertNoCardData(body);
        for (var entry : body.properties()) {
            if (!CREATE_FIELDS.contains(entry.getKey())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Unknown field in request body");
            }
        }
        JsonNode nameNode = body.get("name");
        if (nameNode == null || !nameNode.isString() || nameNode.asString().isBlank() || nameNode.asString().length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "name must be 1 to 255 characters");
        }
        String displayName = null;
        JsonNode displayNode = body.get("displayName");
        if (displayNode != null && !displayNode.isNull()) {
            if (!displayNode.isString() || displayNode.asString().length() > 255) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "displayName must be at most 255 characters");
            }
            displayName = displayNode.asString();
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.createMerchant(nameNode.asString(), displayName));
    }

    @PostMapping(value = "/{id}/rotate-key", produces = MediaType.APPLICATION_JSON_VALUE)
    public AdminMerchantService.RotateKeyResponse rotateKey(@PathVariable UUID id) {
        return service.rotateKey(id);
    }

    @PostMapping(value = "/{id}/disable", produces = MediaType.APPLICATION_JSON_VALUE)
    public AdminMerchantService.MerchantStatusResponse disable(@PathVariable UUID id) {
        return service.disableMerchant(id);
    }

    @PostMapping(value = "/{id}/enable", produces = MediaType.APPLICATION_JSON_VALUE)
    public AdminMerchantService.MerchantStatusResponse enable(@PathVariable UUID id) {
        return service.enableMerchant(id);
    }
}
