package com.finledger.security;

import java.util.UUID;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Resolves the verified {@link AuthenticatedPrincipal} from the Spring SecurityContext.
 * Accepts ONLY {@link FinancialAuthenticationToken}; fails closed otherwise.
 */
@Component
public class SecurityContextPrincipalResolver {

    public AuthenticatedPrincipal requirePrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof FinancialAuthenticationToken token && token.isAuthenticated()) {
            return token.getPrincipal();
        }
        throw new AccessDeniedException("Verified JWT principal is required");
    }

    public UUID requireUserId() {
        return requirePrincipal().userId();
    }
}
