package com.guardianservices.payments.common.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import org.junit.jupiter.api.Test;

class MoneyTest {

    private static final Currency INR = Currency.getInstance("INR");

    @Test
    void plusAndMinus() {
        Money a = Money.of(250_000, "INR");
        Money b = Money.of(50_000, "INR");
        assertThat(a.plus(b)).isEqualTo(Money.of(300_000, "INR"));
        assertThat(a.minus(b)).isEqualTo(Money.of(200_000, "INR"));
        assertThat(b.minus(a).isNegative()).isTrue();
    }

    @Test
    void additionOverflowThrowsInsteadOfWrapping() {
        Money max = new Money(Long.MAX_VALUE, INR);
        assertThatThrownBy(() -> max.plus(Money.of(1, "INR"))).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void subtractionOverflowThrows() {
        Money min = new Money(Long.MIN_VALUE, INR);
        assertThatThrownBy(() -> min.minus(Money.of(1, "INR"))).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void currencyMismatchRejected() {
        assertThatThrownBy(() -> Money.of(1, "INR").plus(Money.of(1, "USD")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mismatch");
    }

    @Test
    void currencyIsMandatory() {
        assertThatThrownBy(() -> new Money(1, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void invalidIsoCodeRejected() {
        assertThatThrownBy(() -> Money.of(1, "XXXX")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void zeroAndSign() {
        assertThat(Money.zero(INR).isPositive()).isFalse();
        assertThat(Money.zero(INR).isNegative()).isFalse();
        assertThat(Money.of(1, "INR").isPositive()).isTrue();
    }
}
