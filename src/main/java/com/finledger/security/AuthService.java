package com.finledger.security;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Authenticates users against ledger.users using BCrypt password verification,
 * enforcing ACTIVE status, timing-safe dummy hashing, and brute-force rate limiting.
 */
@Service
public class AuthService {
    public static final class TooManyLoginAttemptsException extends RuntimeException {
        private final long retryAfterSeconds;

        public TooManyLoginAttemptsException(long retryAfterSeconds) {
            super("Too many login attempts");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private final UserAuthRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService tokenService;
    private final LoginRateLimiter rateLimiter;
    private final String dummyHash;

    public AuthService(
            UserAuthRepository users,
            PasswordEncoder passwordEncoder,
            JwtTokenService tokenService,
            LoginRateLimiter rateLimiter) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.rateLimiter = rateLimiter;
        this.dummyHash = passwordEncoder.encode("timing-mitigation-" + UUID.randomUUID());
    }

    public JwtTokenService.IssuedToken login(String rawEmail, String rawPassword, String clientIp) {
        if (rawEmail == null || rawEmail.isBlank() || rawPassword == null || rawPassword.isEmpty()) {
            throw new BadCredentialsException("Authentication failed");
        }
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        String ip = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();

        var permit = rateLimiter.reserve(email, ip);
        if (permit == null) {
            throw new TooManyLoginAttemptsException(rateLimiter.retryAfterSeconds());
        }

        boolean succeeded = false;
        try {
            var token = authenticate(email, rawPassword);
            succeeded = true;
            return token;
        } finally {
            rateLimiter.complete(permit, succeeded);
        }
    }

    private JwtTokenService.IssuedToken authenticate(String email, String rawPassword) {
        Optional<UserAuthRepository.UserRecord> found = users.findByEmailIgnoreCase(email);
        if (found.isEmpty()) {
            passwordEncoder.matches(rawPassword, dummyHash);
            throw new BadCredentialsException("Authentication failed");
        }

        UserAuthRepository.UserRecord user = found.get();
        boolean passwordOk = passwordEncoder.matches(rawPassword, user.passwordHash());
        if (!passwordOk || !"ACTIVE".equals(user.status())) {
            throw new BadCredentialsException("Authentication failed");
        }

        FinancialRole role = FinancialRole.fromClaim(user.role())
                .orElseThrow(() -> new BadCredentialsException("Authentication failed"));

        return tokenService.issue(user.id(), role);
    }
}
