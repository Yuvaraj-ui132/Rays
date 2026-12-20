package com.rayspay.payments.ledger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeeCalculatorTest {

    @ParameterizedTest
    @CsvSource({
            "1, 0",
            "24, 0",
            "25, 1",
            "49, 1",
            "50, 1",
            "51, 1",
            "74, 1",
            "75, 2",
            "100, 2",
            "101, 2",
            "10000, 200",
            "10000000, 200000"
    })
    void calculatesTwoPercentHalfUpInPaise(long amountPaise, long expectedFee) {
        assertThat(FeeCalculator.calculateFeePaise(amountPaise)).isEqualTo(expectedFee);
    }

    @Test
    void rejectsNonPositiveAmounts() {
        assertThatThrownBy(() -> FeeCalculator.calculateFeePaise(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeeCalculator.calculateFeePaise(-100))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
