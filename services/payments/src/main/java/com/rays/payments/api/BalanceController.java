package com.rays.payments.api;

import com.rays.payments.auth.MerchantApiKeyFilter;
import com.rays.payments.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/v1/balances")
public class BalanceController {

    private final BalanceService balanceService;

    public BalanceController(BalanceService balanceService) {
        this.balanceService = balanceService;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public BalanceResponse getBalances(HttpServletRequest request) {
        Object attr = request.getAttribute(MerchantApiKeyFilter.MERCHANT_ID_ATTR);
        if (!(attr instanceof UUID merchantId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing API key");
        }
        return balanceService.getMerchantBalance(merchantId);
    }
}
