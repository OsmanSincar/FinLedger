package com.finledger.financial;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Component
class FinancialAccess {
    private final JdbcTemplate jdbc;
    private final Optional<CurrentPrincipal> identity;

    FinancialAccess(JdbcTemplate jdbc, Optional<CurrentPrincipal> identity) {
        this.jdbc = jdbc;
        this.identity = identity;
    }

    UUID current() {
        return identity.map(CurrentPrincipal::authenticatedUser).orElseThrow(FinancialAccess::denied);
    }

    String role(UUID actor) {
        return jdbc.queryForList("select role from ledger.users where id=? and status='ACTIVE'", String.class, actor)
                .stream().findFirst().orElseThrow(FinancialAccess::denied);
    }

    void require(UUID actor, String expected) {
        if (!role(actor).equals(expected)) throw denied();
    }

    void requireOwner(UUID actor, UUID account) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select from ledger.accounts where user_id=? and id=?)", Boolean.class, actor, account))) {
            throw denied();
        }
    }

    static AccessDeniedException denied() {
        return new AccessDeniedException("Financial access denied");
    }
}
