package com.finledger.financial;

public final class FinancialResourceException extends RuntimeException {
    public FinancialResourceException() {
        super("Financial resource not found");
    }
}
