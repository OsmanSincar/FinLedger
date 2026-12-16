package com.finledger.security;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Typed, immutable authenticated principal extracted from a validated JWT.
 *
 * <p>Boundary note: This principal certifies cryptographic JWT validity and role claims only.
 * Database-backed user active status (not SUSPENDED/CLOSED) and resource-level account ownership
 * checks are enforced separately in the financial domain layer once user/account tables land.
 */
public record AuthenticatedPrincipal(
        UUID userId,
        Set<FinancialRole> roles,
        String tokenId,
        Instant issuedAt,
        Instant expiresAt) {

    public AuthenticatedPrincipal {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(roles, "roles must not be null");
        if (roles.isEmpty()) {
            throw new IllegalArgumentException("AuthenticatedPrincipal must have at least one role");
        }
        roles = Set.copyOf(roles);
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
    }

    public boolean hasRole(FinancialRole role) {
        return roles.contains(role);
    }

    public boolean isCustomer() {
        return hasRole(FinancialRole.CUSTOMER);
    }

    public boolean isAdmin() {
        return hasRole(FinancialRole.ADMIN);
    }

    public boolean isAuditor() {
        return hasRole(FinancialRole.AUDITOR);
    }
}
