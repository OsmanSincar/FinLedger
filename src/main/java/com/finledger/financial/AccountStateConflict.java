package com.finledger.financial;

public final class AccountStateConflict extends RuntimeException {
    public AccountStateConflict() {
        super("Invalid account state transition");
    }
}
