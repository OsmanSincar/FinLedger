package com.finledger.security;

import java.util.UUID;

import com.finledger.financial.CurrentPrincipal;
import org.springframework.stereotype.Component;

/**
 * Bridges verified JWT {@link FinancialAuthenticationToken} principals into the financial domain's
 * {@link CurrentPrincipal} contract. Fails closed if no verified JWT principal is present.
 */
@Component
public class JwtCurrentPrincipal implements CurrentPrincipal {
    private final SecurityContextPrincipalResolver resolver;

    public JwtCurrentPrincipal(SecurityContextPrincipalResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    public UUID authenticatedUser() {
        return resolver.requireUserId();
    }
}
