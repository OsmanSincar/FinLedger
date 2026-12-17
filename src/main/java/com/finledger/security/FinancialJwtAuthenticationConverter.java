package com.finledger.security;

import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

import org.springframework.core.convert.converter.Converter;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * Maps a cryptographically verified {@link Jwt} into a {@link FinancialAuthenticationToken}
 * backed by {@link AuthenticatedPrincipal} and strict {@link FinancialRole} authorities.
 */
public final class FinancialJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {
    private final UserAuthRepository userAuthRepository;

    public FinancialJwtAuthenticationConverter(UserAuthRepository userAuthRepository) {
        this.userAuthRepository = java.util.Objects.requireNonNull(userAuthRepository);
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        UUID userId = parseSubjectUuid(jwt.getSubject());
        Instant expiresAt = jwt.getExpiresAt();
        if (expiresAt == null) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }
        Set<FinancialRole> tokenRoles = extractRoles(jwt);
        Set<FinancialRole> effectiveRoles = resolveDatabaseAuthorizedRoles(userId, tokenRoles);
        var principal = new AuthenticatedPrincipal(
                userId,
                effectiveRoles,
                jwt.getId(),
                jwt.getIssuedAt(),
                expiresAt);
        var authorities = effectiveRoles.stream()
                .map(FinancialRole::toGrantedAuthority)
                .toList();
        return new FinancialAuthenticationToken(principal, authorities);
    }

    private Set<FinancialRole> resolveDatabaseAuthorizedRoles(UUID userId, Set<FinancialRole> tokenRoles) {
        FinancialRole activeDbRole;
        try {
            activeDbRole = userAuthRepository.findActiveRole(userId)
                    .orElseThrow(() -> new InvalidBearerTokenException("Invalid authentication token"));
        } catch (DataAccessException unavailable) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }
        if (!tokenRoles.contains(activeDbRole)) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }
        return Set.of(activeDbRole);
    }

    private static UUID parseSubjectUuid(String subject) {
        if (subject == null || subject.isBlank()) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }
        try {
            return UUID.fromString(subject.trim());
        } catch (IllegalArgumentException ex) {
            throw new InvalidBearerTokenException("Invalid authentication token", ex);
        }
    }

    private static Set<FinancialRole> extractRoles(Jwt jwt) {
        EnumSet<FinancialRole> parsed = EnumSet.noneOf(FinancialRole.class);
        Object rolesClaim = jwt.getClaim("roles");
        Object roleClaim = jwt.getClaim("role");

        if (rolesClaim instanceof Collection<?> items) {
            for (Object item : items) {
                if (!(item instanceof String s)) {
                    throw new InvalidBearerTokenException("Invalid authentication token");
                }
                FinancialRole role = FinancialRole.fromClaim(s)
                        .orElseThrow(() -> new InvalidBearerTokenException("Invalid authentication token"));
                parsed.add(role);
            }
        } else if (rolesClaim != null) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }

        if (roleClaim instanceof String s) {
            FinancialRole role = FinancialRole.fromClaim(s)
                    .orElseThrow(() -> new InvalidBearerTokenException("Invalid authentication token"));
            parsed.add(role);
        } else if (roleClaim != null) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }

        if (parsed.isEmpty()) {
            throw new InvalidBearerTokenException("Invalid authentication token");
        }
        return parsed;
    }
}
