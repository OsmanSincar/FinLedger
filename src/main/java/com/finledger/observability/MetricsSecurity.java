package com.finledger.observability;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.AuthenticationEntryPoint;

@Configuration(proxyBeanMethods = false)
@Profile("monitoring")
class MetricsSecurity {
    @Bean
    @Order(0)
    SecurityFilterChain metricsFilterChain(HttpSecurity http,
            @Value("${finledger.monitoring.password-file}") Path passwordFile) throws Exception {
        String password = Files.readString(passwordFile).strip();
        if (password.length() < 24) throw new IllegalStateException("Monitoring password must be at least 24 characters");
        byte[] expected = password.getBytes(StandardCharsets.UTF_8);
        AuthenticationEntryPoint challenge = (request, response, failure) -> {
            response.setStatus(401);
            response.setHeader("WWW-Authenticate", "Basic realm=\"FinLedger metrics\"");
        };
        return http
                .securityMatcher("/actuator/prometheus")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authenticationManager(auth -> {
                    if (!"prometheus".equals(auth.getName()) || !(auth.getCredentials() instanceof String supplied)
                            || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                        throw new BadCredentialsException("Invalid scrape credentials");
                    }
                    return UsernamePasswordAuthenticationToken.authenticated("prometheus", null,
                            List.of(new SimpleGrantedAuthority("METRICS_SCRAPER")));
                })
                .httpBasic(basic -> basic.authenticationEntryPoint(challenge))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(challenge))
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                        .hasAuthority("METRICS_SCRAPER").anyRequest().denyAll())
                .build();
    }
}
