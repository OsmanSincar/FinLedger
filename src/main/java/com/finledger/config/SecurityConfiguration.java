package com.finledger.config;

import com.finledger.security.FinancialJwtAuthenticationConverter;
import com.finledger.security.SanitizedSecurityErrorWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
 * <p>CSRF protection is intentionally disabled because authentication uses stateless
 * Authorization Bearer JWT tokens with zero session cookies or browser form login.
 * All non-public endpoints remain default-denied until explicitly authorized.
 */
@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
class SecurityConfiguration {

    // Suppress Spring Security's generated development user; no synthetic users exist.
    @Bean
    InMemoryUserDetailsManager users() {
        return new InMemoryUserDetailsManager();
    }

    @Bean
    SecurityFilterChain security(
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
