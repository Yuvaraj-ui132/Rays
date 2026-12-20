package com.rayspay.payments.ledger;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerJwtSignerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void failsClosedWhenSecretMissingOrTooShort() {
        assertThatThrownBy(() -> new LedgerJwtSigner("", "ledgerguard", objectMapper))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new LedgerJwtSigner(null, "ledgerguard", objectMapper))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new LedgerJwtSigner("too-short-secret-31-bytes-12345", "ledgerguard", objectMapper))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void mintsShortLivedHs256JwtWithExpectedClaims() {
        LedgerJwtSigner signer = new LedgerJwtSigner(
                "0123456789abcdef0123456789abcdef0123456789abcdef",
                "ledgerguard",
                objectMapper
        );
        String token = signer.mintToken(LedgerJwtSigner.PAYMENTS_IDENTITY, List.of("INGESTION"));
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);

        Base64.Decoder decoder = Base64.getUrlDecoder();
        JsonNode header = objectMapper.readTree(new String(decoder.decode(parts[0]), StandardCharsets.UTF_8));
        JsonNode claims = objectMapper.readTree(new String(decoder.decode(parts[1]), StandardCharsets.UTF_8));

        assertThat(header.get("alg").asString()).isEqualTo("HS256");
        assertThat(header.get("typ").asString()).isEqualTo("JWT");
        assertThat(claims.get("sub").asString()).isEqualTo("rayspay-payments");
        assertThat(claims.get("iss").asString()).isEqualTo("ledgerguard");
        assertThat(claims.get("roles").get(0).asString()).isEqualTo("INGESTION");
        long iat = claims.get("iat").longValue();
        long exp = claims.get("exp").longValue();
        assertThat(exp - iat).isEqualTo(60L);
    }
}
