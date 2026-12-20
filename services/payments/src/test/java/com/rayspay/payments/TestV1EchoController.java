package com.rayspay.payments;

import com.rayspay.payments.auth.MerchantApiKeyFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Test-only controller exercising {@link MerchantApiKeyFilter} on {@code /v1/**} without adding production v1 endpoints.
 */
@RestController
@RequestMapping("/v1/_test")
class TestV1EchoController {

    @GetMapping("/whoami")
    Map<String, String> whoami(HttpServletRequest request) {
        UUID merchantId = (UUID) request.getAttribute(MerchantApiKeyFilter.MERCHANT_ID_ATTR);
        return Map.of("merchantId", merchantId.toString());
    }
}
