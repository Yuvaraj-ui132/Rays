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
    void calculatesBreakdownForMerchantAndCustomerFeePayer() {
        var merchant = FeeCalculator.calculateBreakdown(10_000L, "merchant");
        assertThat(merchant.amountPaise()).isEqualTo(10_000L);
        assertThat(merchant.feePaise()).isEqualTo(200L);
        assertThat(merchant.totalPaise()).isEqualTo(10_000L);
        assertThat(merchant.netToMerchantPaise()).isEqualTo(9_800L);
        assertThat(merchant.customerFeePaise()).isZero();
        assertThat(merchant.feePayer()).isEqualTo("merchant");

        var customer = FeeCalculator.calculateBreakdown(10_000L, "customer");
        assertThat(customer.amountPaise()).isEqualTo(10_000L);
        assertThat(customer.feePaise()).isEqualTo(200L);
        assertThat(customer.totalPaise()).isEqualTo(10_200L);
        assertThat(customer.netToMerchantPaise()).isEqualTo(10_000L);
        assertThat(customer.customerFeePaise()).isEqualTo(200L);
        assertThat(customer.feePayer()).isEqualTo("customer");

        // Tiny amount (fee == 0)
        var tiny = FeeCalculator.calculateBreakdown(24L, "customer");
        assertThat(tiny.feePaise()).isZero();
        assertThat(tiny.totalPaise()).isEqualTo(24L);
        assertThat(tiny.netToMerchantPaise()).isEqualTo(24L);

        // Rounding boundary (25 paise -> fee 1 paisa)
        var boundary = FeeCalculator.calculateBreakdown(25L, "customer");
        assertThat(boundary.feePaise()).isEqualTo(1L);
        assertThat(boundary.totalPaise()).isEqualTo(26L);
        assertThat(boundary.netToMerchantPaise()).isEqualTo(25L);
    }

    @Test
    void rejectsNonPositiveAmounts() {
        assertThatThrownBy(() -> FeeCalculator.calculateFeePaise(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeeCalculator.calculateFeePaise(-100))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
