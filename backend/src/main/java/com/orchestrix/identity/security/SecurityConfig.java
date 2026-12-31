package com.orchestrix.identity.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.orchestrix.common.config.OrchestrixProperties;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * JWT authentication. POST /api/v1/auth/login checks email + BCrypt password and returns an HS256 token that is valid for
 * 8 hours by default; every other /api endpoint needs "Authorization: Bearer ...". SessionFilter then checks that the
 * token's session was not ended by a sign-out or an account change (ADR-052).
 * Authorization (workspace membership and role) happens per request in WorkspaceAccessService.
 */
@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /** The page loads everything from its own origin. A script injected into it is not run and cannot send the token elsewhere. */
    static final String CONTENT_SECURITY_POLICY = "default-src 'self'; img-src 'self' data:; object-src 'none'; "
            + "base-uri 'none'; frame-ancestors 'none'; form-action 'self'";

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper objectMapper, SessionStore sessions,
                                            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) throws Exception {
        http
                .csrf(csrf -> csrf.disable()) // no cookies/sessions, so CSRF does not apply
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY)))
                .authorizeHttpRequests(auth -> auth
                        // CVE-2026-59413: before Spring Boot 4.1.3, ?path= replaced the part of the address that the rules
                        // below allow. The library is fixed now; this rule stays as a second layer.
                        .requestMatchers(new AndRequestMatcher(
                                PathPatternRequestMatcher.withDefaults().matcher("/actuator/health/**"),
                                request -> request.getParameterMap().containsKey("path"))).denyAll()
                        // Prometheus scrapes without a token. Metrics carry no ids or user data (see OrchestrixMetrics);
                        // in production, serve actuator on an internal-only port instead.
                        .requestMatchers("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/info",
                                "/actuator/prometheus", "/api/v1/auth/login", "/api/v1/auth/register", "/api/v1/auth/options").permitAll()
                        // The built UI, when it is packaged into the jar (Dockerfile). It holds no data.
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/assets/**", "/favicon.png",
                                "/apple-touch-icon.png").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint((request, response, ex) ->
                                writeProblem(objectMapper, response, HttpStatus.UNAUTHORIZED, "Unauthorized",
                                        "A valid bearer token is required")))
                .addFilterAfter(new SessionFilter(sessions, errors), BearerTokenAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, e) ->
                                writeProblem(objectMapper, response, HttpStatus.UNAUTHORIZED, "Unauthorized",
                                        "A valid bearer token is required"))
                        .accessDeniedHandler((request, response, e) ->
                                writeProblem(objectMapper, response, HttpStatus.FORBIDDEN, "Forbidden", "Access denied")));
        return http.build();
    }

    private static void writeProblem(ObjectMapper mapper, jakarta.servlet.http.HttpServletResponse response,
                                     HttpStatus status, String title, String detail) throws java.io.IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(),
                Map.of("type", "about:blank", "title", title, "status", status.value(), "detail", detail));
    }

    /**
     * The values printed in application.yml and .env.example. They are in the repository, so anyone
     * could sign a valid token with them. They are never used as the key.
     */
    static final Set<String> PUBLIC_SECRETS = Set.of(
            "local-dev-only-secret-change-me-0123456789",
            "replace-with-a-long-random-string-of-32-plus-chars");

    /**
     * Without a private secret, each start gets its own random key. Local development still works
     * with no setup, but a restart signs everyone out, and nodes reject each other's tokens.
     */
    @Bean
    SecretKey jwtSigningKey(OrchestrixProperties properties) {
        String secret = properties.security().jwtSecret();
        if (PUBLIC_SECRETS.contains(secret)) {
            log.warn("ORCHESTRIX_JWT_SECRET is not set to a private value. Using a random signing key: "
                    + "tokens stop working when this process restarts and are not accepted by other nodes.");
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            return new SecretKeySpec(random, "HmacSHA256");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException("ORCHESTRIX_JWT_SECRET must be at least 32 bytes for HS256");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey key) {
        return NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
