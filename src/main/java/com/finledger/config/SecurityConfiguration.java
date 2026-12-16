package com.finledger.config;

import com.finledger.security.FinancialJwtAuthenticationConverter;
import com.finledger.security.SanitizedSecurityErrorWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Stateless OAuth2 Resource Server JWT security configuration.
 *
 * <p>Chain 1 (@Order(1)): Financial REST API routes requiring verified JWT authentication.
 * Chain 2 (@Order(2)): Public health/system/login endpoints and default-deny for all other paths.
 * CSRF is intentionally disabled because authentication uses stateless Bearer JWTs with zero session cookies.
 */
@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
class SecurityConfiguration {

    @Bean
    InMemoryUserDetailsManager users() {
        return new InMemoryUserDetailsManager();
    }

    @Bean
    @Order(1)
    SecurityFilterChain financialApiSecurity(
            HttpSecurity http,
            JwtDecoder jwtDecoder,
            FinancialJwtAuthenticationConverter jwtConverter) throws Exception {
        return http
                .securityMatcher("/api/v1/accounts/**", "/api/v1/transfers/**",
                        "/api/v1/transactions/**", "/api/v1/reconciliation/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtConverter))
                        .authenticationEntryPoint((request, response, ex) -> {
                            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                            SanitizedSecurityErrorWriter.writeFinancialUnauthorized(response);
                        })
                        .accessDeniedHandler((request, response, ex) ->
                                SanitizedSecurityErrorWriter.writeFinancialForbidden(response)))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) -> {
                            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                            SanitizedSecurityErrorWriter.writeFinancialUnauthorized(response);
                        })
                        .accessDeniedHandler((request, response, ex) ->
                                SanitizedSecurityErrorWriter.writeFinancialForbidden(response)))
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain defaultSecurity(
            HttpSecurity http,
            JwtDecoder jwtDecoder,
            FinancialJwtAuthenticationConverter jwtConverter) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/api/v1/system/info").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtConverter))
                        .authenticationEntryPoint((request, response, ex) ->
                                SanitizedSecurityErrorWriter.writeUnauthorized(response))
                        .accessDeniedHandler((request, response, ex) ->
                                SanitizedSecurityErrorWriter.writeForbidden(response)))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) ->
                                SanitizedSecurityErrorWriter.writeForbidden(response))
                        .accessDeniedHandler((request, response, ex) ->
                                SanitizedSecurityErrorWriter.writeForbidden(response)))
                .build();
    }
}
