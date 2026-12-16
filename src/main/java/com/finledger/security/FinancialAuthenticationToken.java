package com.finledger.security;

import java.util.Collection;
import java.util.Objects;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;

/**
 * Stateless Spring Security authentication token carrying {@link AuthenticatedPrincipal}.
 * Never retains raw bearer token strings in {@link #getCredentials()}.
 */
public final class FinancialAuthenticationToken extends AbstractAuthenticationToken {
    private final AuthenticatedPrincipal principal;

    public FinancialAuthenticationToken(
            AuthenticatedPrincipal principal,
            Collection<? extends GrantedAuthority> authorities) {
        super(authorities);
        this.principal = Objects.requireNonNull(principal, "principal must not be null");
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public AuthenticatedPrincipal getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.userId().toString();
    }
}
