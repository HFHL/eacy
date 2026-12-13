package com.eacy.api.access;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.StringUtils;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class AccessSecurity {
    static final String ME = "/api/access/me";

    @Bean
    JwtDecoder accessDecoder(@Value("${eacy.auth.issuer}") String issuer,
                             @Value("${eacy.auth.audience}") String audience,
                             @Value("${eacy.auth.public-key}") String publicKey) throws GeneralSecurityException {
        if (issuer.isBlank() && audience.isBlank() && publicKey.isBlank()) {
            return token -> { throw new BadJwtException("Authentication not configured"); };
        }
        if (issuer.isBlank() || audience.isBlank() || publicKey.isBlank()) {
            throw new IllegalStateException("Incomplete Eacy authentication configuration");
        }
        var spec = new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey));
        var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
        if (key.getModulus().bitLength() < 2048) {
            throw new IllegalArgumentException("RSA public key must be at least 2048 bits");
        }
        var decoder = NimbusJwtDecoder.withPublicKey(key).signatureAlgorithm(SignatureAlgorithm.RS256).build();
        // Both values are case-sensitive identity keys. URL conversion would normalize the issuer.
        decoder.setClaimSetConverter(MappedJwtClaimSetConverter.withDefaults(Map.of(
                JwtClaimNames.ISS, raw -> raw instanceof String value ? value : null,
                JwtClaimNames.SUB, raw -> raw instanceof String value ? value : null)));
        var timestamps = new JwtTimestampValidator(Duration.ZERO);
        timestamps.setAllowEmptyExpiryClaim(false);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestamps, new JwtIssuerValidator(issuer), new JwtAudienceValidator(audience),
                new JwtClaimValidator<String>(JwtClaimNames.SUB, StringUtils::hasText)));
        return decoder;
    }

    @Bean
    @Order(1)
    SecurityFilterChain access(HttpSecurity http, JwtDecoder decoder) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, error) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            response.setStatus(401);
        };
        return http.securityMatcher(ME)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .authorizeHttpRequests(r -> r.requestMatchers(HttpMethod.GET, ME).authenticated()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, error) -> response.setStatus(403)))
                .oauth2ResourceServer(o -> o.authenticationEntryPoint(unauthorized)
                        .jwt(j -> j.decoder(decoder)
                                // Token roles and scopes never turn into application permissions.
                                .jwtAuthenticationConverter(jwt -> new JwtAuthenticationToken(jwt, List.of()))))
                .build();
    }

    @Bean
    SecurityFilterChain closedByDefault(HttpSecurity http) throws Exception {
        return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .authorizeHttpRequests(r -> r.requestMatchers(HttpMethod.GET,
                        "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")
                        .permitAll().anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, error) -> response.setStatus(404))
                        .accessDeniedHandler((request, response, error) -> response.setStatus(404)))
                .build();
    }
}
