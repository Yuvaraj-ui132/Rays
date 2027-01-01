package com.rays.payments.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SessionTokenGeneratorTest {

    @Test
    void generatesValidUniqueHashedSessionTokens() {
        SessionTokenGenerator generator = new SessionTokenGenerator();
        SessionTokenGenerator.GeneratedSessionToken first = generator.generate();
        SessionTokenGenerator.GeneratedSessionToken second = generator.generate();

        assertThat(first.plaintextToken()).startsWith(SessionTokenGenerator.TOKEN_TYPE_PREFIX);
        assertThat(first.plaintextToken()).hasSize(51);
        assertThat(SessionTokenGenerator.hasValidFormat(first.plaintextToken())).isTrue();
        assertThat(first.tokenPrefix()).hasSize(SessionTokenGenerator.LOOKUP_PREFIX_LENGTH);
        assertThat(first.plaintextToken()).startsWith(first.tokenPrefix());
        assertThat(first.tokenHash()).hasSize(64);
        assertThat(first.tokenHash()).isEqualTo(SessionTokenGenerator.sha256Hex(first.plaintextToken()));
        assertThat(first.plaintextToken()).isNotEqualTo(second.plaintextToken());
        assertThat(first.tokenHash()).isNotEqualTo(second.tokenHash());
    }

    @Test
    void rejectsMalformedTokens() {
        assertThat(SessionTokenGenerator.hasValidFormat(null)).isFalse();
        assertThat(SessionTokenGenerator.hasValidFormat("")).isFalse();
        assertThat(SessionTokenGenerator.hasValidFormat("rk_test_" + "a".repeat(43))).isFalse();
        assertThat(SessionTokenGenerator.hasValidFormat("rs_test_" + "a".repeat(42))).isFalse();
        assertThat(SessionTokenGenerator.hasValidFormat("rs_test_" + "a".repeat(44))).isFalse();
        assertThat(SessionTokenGenerator.hasValidFormat("rs_test_" + "!".repeat(43))).isFalse();
        assertThat(SessionTokenGenerator.extractLookupPrefix("invalid")).isNull();
    }
}
