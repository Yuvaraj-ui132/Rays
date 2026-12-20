package com.rayspay.payments.merchant;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/merchants")
public class InternalMerchantController {

    private final MerchantBootstrapService merchantBootstrapService;

    public InternalMerchantController(MerchantBootstrapService merchantBootstrapService) {
        this.merchantBootstrapService = merchantBootstrapService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreateMerchantResponse createMerchant(@Valid @RequestBody CreateMerchantRequest request) {
        return merchantBootstrapService.createMerchant(request.name());
    }
}
