package com.rayspay.payments.auth;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyGeneratorTest {

    private final ApiKeyGenerator generator = new ApiKeyGenerator();

    @Test
    void generatesTestModeKeyWithAtLeast32RandomBytesAndSha256Hash() {
        Set<String> seenKeys = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            ApiKeyGenerator.GeneratedApiKey generated = generator.generate();
            assertThat(generated.plaintextKey()).startsWith("rk_test_");
            assertThat(ApiKeyGenerator.hasValidFormat(generated.plaintextKey())).isTrue();

            String suffix = generated.plaintextKey().substring("rk_test_".length());
            byte[] decoded = Base64.getUrlDecoder().decode(suffix);
            assertThat(decoded.length).isGreaterThanOrEqualTo(32);

            assertThat(generated.keyPrefix()).isEqualTo(generated.plaintextKey().substring(0, 16));
            assertThat(generated.keyHash()).matches("^[0-9a-f]{64}$");
            assertThat(generated.keyHash()).isEqualTo(ApiKeyGenerator.sha256Hex(generated.plaintextKey()));
            assertThat(seenKeys.add(generated.plaintextKey())).isTrue();
        }
    }

    @Test
    void rejectsNonTestOrMalformedKeys() {
        assertThat(ApiKeyGenerator.hasValidFormat(null)).isFalse();
        assertThat(ApiKeyGenerator.hasValidFormat("")).isFalse();
        assertThat(ApiKeyGenerator.hasValidFormat("wrong_prefix_" + "a".repeat(43))).isFalse();
        assertThat(ApiKeyGenerator.hasValidFormat("rk_test_too_short")).isFalse();
        assertThat(ApiKeyGenerator.hasValidFormat("rk_test_abc+def/12345678901234567890123456789012345=")).isFalse();
    }
}
