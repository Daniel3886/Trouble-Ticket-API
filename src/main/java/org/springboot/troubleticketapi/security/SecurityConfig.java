package org.springboot.troubleticketapi.security;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springboot.troubleticketapi.common.ErrorCode;
import org.springboot.troubleticketapi.common.RequestIdFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http, RequestIdFilter requestIdFilter, JsonSecurityErrorHandler errorHandler) {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(
                        auth -> auth.requestMatchers("/swagger-ui/**", "/v3/api-docs/**", "/actuator/health/**")
                                .permitAll()
                                .requestMatchers("/error")
                                .permitAll()
                                .requestMatchers("/api/v1/**", "/actuator/**")
                                .authenticated()
                                .anyRequest()
                                .denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(((request, response, authException) ->
                                errorHandler.write(request, response, ErrorCode.UNAUTHORIZED)))
                        .accessDeniedHandler((request, response, exception) ->
                                errorHandler.write(request, response, ErrorCode.FORBIDDEN)))
                .oauth2ResourceServer(oauth2 -> oauth2.authenticationEntryPoint((request, response, exception) ->
                                errorHandler.write(request, response, ErrorCode.UNAUTHORIZED))
                        .jwt(jwt -> {}));

        http.addFilterBefore(requestIdFilter, BearerTokenAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    JwtDecoder jwtDecoder(@Value("${app.security.jwt-secret}") String jwtSecret) {
        SecretKey key = new SecretKeySpec(jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        OAuth2TokenValidator<Jwt> expRequired = new JwtClaimValidator<Instant>(JwtClaimNames.EXP, exp -> exp != null);

        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(List.of(expRequired)));
        return decoder;
    }
}
