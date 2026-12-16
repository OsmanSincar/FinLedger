package com.finledger.security;

import java.util.Optional;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * Authoritative financial RBAC roles matching the domain specification.
 */
public enum FinancialRole {
    CUSTOMER,
    ADMIN,
    AUDITOR;

    public String authority() {
        return "ROLE_" + name();
    }

    public GrantedAuthority toGrantedAuthority() {
        return new SimpleGrantedAuthority(authority());
    }

    public static Optional<FinancialRole> fromClaim(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String normalized = value.trim().toUpperCase();
        if (normalized.startsWith("ROLE_")) {
            normalized = normalized.substring("ROLE_".length());
        }
        for (FinancialRole role : values()) {
            if (role.name().equals(normalized)) {
                return Optional.of(role);
            }
        }
        return Optional.empty();
    }
}
