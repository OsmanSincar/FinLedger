package com.finledger.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * Writes sanitized JSON security error responses without exposing cryptographic details,
 * token claims, stack traces, or internal configuration state.
 */
public final class SanitizedSecurityErrorWriter {
    private SanitizedSecurityErrorWriter() {}

    public static void writeUnauthorized(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.UNAUTHORIZED, "{\"error\":\"unauthorized\",\"message\":\"Authentication failed\"}");
    }

    public static void writeForbidden(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.FORBIDDEN, "{\"error\":\"forbidden\",\"message\":\"Access denied\"}");
    }

    public static void writeFinancialUnauthorized(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.UNAUTHORIZED,
                "{\"code\":\"AUTHENTICATION_REQUIRED\",\"message\":\"Authentication is required.\",\"transactionId\":null}");
    }

    public static void writeFinancialForbidden(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.FORBIDDEN,
                "{\"code\":\"FORBIDDEN\",\"message\":\"This operation is forbidden.\",\"transactionId\":null}");
    }

    private static void write(HttpServletResponse response, HttpStatus status, String body) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(body);
    }
}
