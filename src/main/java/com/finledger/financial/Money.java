package com.finledger.financial;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

public record Money(BigDecimal amount, Currency currency) {
    public enum Currency { TRY, USD, EUR }
    public static final BigDecimal MAX = new BigDecimal("999999999999999.99");

    public Money {
        Objects.requireNonNull(currency);
        if (amount.abs().compareTo(MAX) > 0 || amount.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("Money outside exact two-decimal bounds");
        }
        amount = amount.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static Money parse(String amount, String currency) {
        return new Money(new BigDecimal(amount), Currency.valueOf(currency));
    }

    public Money positive() {
        if (amount.signum() <= 0) throw new IllegalArgumentException("Positive amount required");
        return this;
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(amount.add(other.amount), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(amount.subtract(other.amount), currency);
    }

    private void requireSameCurrency(Money other) {
        if (currency != other.currency) throw new IllegalArgumentException("Currency mismatch");
    }
}
