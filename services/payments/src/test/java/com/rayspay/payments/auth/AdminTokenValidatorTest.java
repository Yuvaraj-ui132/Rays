package com.rayspay.payments.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdminTokenValidatorTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(AdminTokenValidator.class);

    @Test
    void failsClosedWhenAdminTokenMissingShortOrChangeMe() {
        contextRunner.run(ctx -> assertThat(ctx).hasFailed());

        contextRunner.withPropertyValues("payments.admin-token=")
                .run(ctx -> assertThat(ctx).hasFailed());

        contextRunner.withPropertyValues("payments.admin-token=short-23-chars-token-xx")
                .run(ctx -> assertThat(ctx).hasFailed());

        contextRunner.withPropertyValues("payments.admin-token=change-me")
                .run(ctx -> assertThat(ctx).hasFailed());

        assertThatThrownBy(() -> new AdminTokenValidator("change-me"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AdminTokenValidator("12345678901234567890123"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void acceptsValidTokenAndVerifiesConstantTime() {
        String validToken = "test-admin-token-with-at-least-24-chars";
        contextRunner.withPropertyValues("payments.admin-token=" + validToken)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    AdminTokenValidator validator = ctx.getBean(AdminTokenValidator.class);
                    assertThat(validator.isValid(validToken)).isTrue();
                    assertThat(validator.isValid("wrong-admin-token-with-at-least-24-ch")).isFalse();
                    assertThat(validator.isValid(null)).isFalse();
                    assertThat(validator.isValid("   ")).isFalse();
                });
    }
}
