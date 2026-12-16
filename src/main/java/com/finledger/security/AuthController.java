package com.finledger.security;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stateless login endpoint backed by ledger.users and RS256 JWT issuance.
 * Never exposes administrative registration or unverified synthetic token issuance.
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    public record LoginRequest(
            @NotBlank @Size(max = 255) String email,
            @NotBlank @Size(max = 256) String password) {}

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest request, HttpServletRequest httpRequest) {
        try {
            JwtTokenService.IssuedToken token = authService.login(
                    request.email(), request.password(), httpRequest.getRemoteAddr());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(token);
        } catch (AuthService.TooManyLoginAttemptsException limited) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(limited.retryAfterSeconds()))
                    .body(Map.of("error", "too_many_requests", "message", "Too many authentication attempts"));
        } catch (BadCredentialsException failed) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("error", "unauthorized", "message", "Authentication failed"));
        }
    }
}
