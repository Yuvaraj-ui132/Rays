package com.rayspay.payments.checkout;

import com.rayspay.payments.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CheckoutUrlValidatorTest {

    @Test
    void acceptsValidHttpAndHttpsUrlsWithoutUserinfo() {
        assertThat(CheckoutUrlValidator.validateOptionalUrl(null, "success_url")).isNull();
        assertThat(CheckoutUrlValidator.validateOptionalUrl("  ", "success_url")).isNull();
        assertThat(CheckoutUrlValidator.validateOptionalUrl("https://merchant.example/ok?ref=1", "success_url"))
                .isEqualTo("https://merchant.example/ok?ref=1");
        assertThat(CheckoutUrlValidator.validateOptionalUrl("http://127.0.0.1:4000/done", "cancel_url"))
                .isEqualTo("http://127.0.0.1:4000/done");
    }

    @Test
    void rejectsNonHttpSchemesUserinfoAndOverlongUrls() {
        assertThatThrownBy(() -> CheckoutUrlValidator.validateOptionalUrl("javascript:alert(1)", "success_url"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> CheckoutUrlValidator.validateOptionalUrl("upi://pay?pa=x@y", "success_url"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> CheckoutUrlValidator.validateOptionalUrl("https://user:pass@merchant.example/ok", "success_url"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> CheckoutUrlValidator.validateOptionalUrl(
                "https://merchant.example/" + "a".repeat(2050), "success_url"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void tokenGeneratorProducesValidBase64UrlTokenAndSha256Hash() {
        String token = CheckoutTokenGenerator.generateToken();
        assertThat(CheckoutTokenGenerator.isValidFormat(token)).isTrue();
        assertThat(CheckoutTokenGenerator.isValidFormat("bad-token")).isFalse();
        assertThat(CheckoutTokenGenerator.hashToken(token)).hasSize(64);
    }
}
