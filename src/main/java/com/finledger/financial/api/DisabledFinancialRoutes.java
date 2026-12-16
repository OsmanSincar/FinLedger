package com.finledger.financial.api;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class DisabledFinancialRoutes {
    @Bean
    @Order(1)
    SecurityFilterChain disabledFinancialFilterChain(HttpSecurity http) throws Exception {
        return http
                .securityMatcher("/api/v1/accounts/**", "/api/v1/transfers/**",
                        "/api/v1/transactions/**", "/api/v1/reconciliation/**")
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // Every request in this chain is denied. CSRF must not mask the authentication response.
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth.anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) -> {
                            response.setHeader("WWW-Authenticate", "Bearer");
                            write(response, 401, "AUTHENTICATION_REQUIRED", "Authentication is required.");
                        })
                        .accessDeniedHandler((request, response, failure) ->
                                write(response, 403, "FORBIDDEN", "This operation is forbidden.")))
                .build();
    }

    private static void write(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("""
                {"code":"%s","message":"%s","transactionId":null}
                """.formatted(code, message));
    }
}
