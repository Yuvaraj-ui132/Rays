package com.rays.payments.webhook;

import com.rays.payments.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookUrlValidatorTest {

    private static String makeLuhnValid(String prefixDigits) {
        for (int check = 0; check <= 9; check++) {
            String candidate = prefixDigits + check;
            int sum = 0;
            boolean dbl = false;
            for (int i = candidate.length() - 1; i >= 0; i--) {
                int d = candidate.charAt(i) - '0';
                if (dbl) {
                    d *= 2;
                    if (d > 9) d -= 9;
                }
                sum += d;
                dbl = !dbl;
            }
            if (sum % 10 == 0) return candidate;
        }
        throw new IllegalStateException("No check digit");
    }

    @Test
    void enforcesHttpsUnlessAllowInsecureIsTrue() {
        assertThat(WebhookUrlValidator.validate("https://example.com/webhooks", false))
                .isEqualTo("https://example.com/webhooks");
        assertThatThrownBy(() -> WebhookUrlValidator.validate("http://example.com/webhooks", false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("INVALID_WEBHOOK_URL"));
        assertThat(WebhookUrlValidator.validate("http://merchant-receiver:4001/webhooks", true))
                .isEqualTo("http://merchant-receiver:4001/webhooks");
    }

    @Test
    void rejectsCredentialsFragmentsOversizedMalformedAndNonHttpSchemes() {
        for (String bad : new String[]{
                "",
                "   ",
                "ftp://example.com/hook",
                "https://user:pass@example.com/hook",
                "https://example.com/hook#frag",
                "not a url",
                "https://example.com/" + "a".repeat(2040)
        }) {
            assertThatThrownBy(() -> WebhookUrlValidator.validate(bad, true))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
    }

    @Test
    void rejectsCardLikeStringsWithoutEchoing() {
        String pan = makeLuhnValid("453914880343646");
        String url = "https://example.com/hooks/" + pan;
        assertThatThrownBy(() -> WebhookUrlValidator.validate(url, false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(apiEx.getCode()).isEqualTo("REAL_CARD_DATA_REJECTED");
                    assertThat(apiEx.getMessage()).doesNotContain(pan);
                });
    }

    @Test
    void rejectsPrivateLoopbackMetadataHostsAndEncodedIpsWhenInsecureDisabled() {
        for (String blocked : new String[]{
                "https://localhost/hook",
                "https://LOCALHOST./hook",
                "https://sub.localhost/hook",
                "https://payments.internal/hook",
                "https://printer.local/hook",
                "https://127.0.0.1/hook",
                "https://127.1/hook",
                "https://2130706433/hook",
                "https://0177.0.0.1/hook",
                "https://0x7f.1/hook",
                "https://0x7f000001/hook",
                "https://10.0.0.1/hook",
                "https://172.16.0.1/hook",
                "https://172.31.255.254/hook",
                "https://192.168.1.10/hook",
                "https://169.254.169.254/latest/meta-data/",
                "https://0.0.0.0/hook",
                "https://100.64.0.1/hook",
                "https://[::1]/hook",
                "https://[::]/hook",
                "https://[fc00::1]/hook",
                "https://[fd12:3456::1]/hook",
                "https://[fe80::1]/hook",
                "https://[::ffff:127.0.0.1]/hook",
                "https://[::ffff:7f00:1]/hook",
                "https://[::ffff:169.254.169.254]/hook",
                "https://user:pass@public.example/hook"
        }) {
            assertThatThrownBy(() -> WebhookUrlValidator.validate(blocked, false))
                    .as("Expected blocked URL: %s", blocked)
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("INVALID_WEBHOOK_URL"));
        }

        // Valid public HTTPS URLs (including public IPv4 literal) still pass
        assertThat(WebhookUrlValidator.validate("https://hooks.stripe.com/events", false))
                .isEqualTo("https://hooks.stripe.com/events");
        assertThat(WebhookUrlValidator.validate("https://93.184.216.34/webhook", false))
                .isEqualTo("https://93.184.216.34/webhook");
    }
}
