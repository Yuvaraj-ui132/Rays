package com.rayspay.payments.api;

import com.rayspay.payments.common.ApiException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentCursorTest {

    @Test
    void encodesAndDecodesWithMicrosecondPrecision() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID id = UUID.randomUUID();

        PaymentCursor original = new PaymentCursor(now, id);
        String encoded = original.encode();
        PaymentCursor decoded = PaymentCursor.decode(encoded);

        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void rejectsMalformedCursors() {
        assertThatThrownBy(() -> PaymentCursor.decode("not-base64!!!")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PaymentCursor.decode("YWJj")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PaymentCursor.decode("")).isInstanceOf(ApiException.class);
    }
}
