package com.orchestrix.identity.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.orchestrix.common.config.OrchestrixProperties;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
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
import org.springframework.security.web.SecurityFilterChain;

/**
 * Stateless JWT authentication. POST /api/v1/auth/login checks email + BCrypt password and
 * returns a short-lived HS256 token; every other /api endpoint needs "Authorization: Bearer ...".
 * Authorization (workspace membership and role) happens per request in WorkspaceAccessService.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper objectMapper) throws Exception {
        http
                .csrf(csrf -> csrf.disable()) // no cookies/sessions, so CSRF does not apply
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Prometheus scrapes without a token. Metrics carry no ids or user data (see OrchestrixMetrics);
                        // in production, serve actuator on an internal-only port instead.
                        .requestMatchers("/actuator/health", "/actuator/info", "/actuator/prometheus", "/api/v1/auth/login").permitAll()
                        // The built UI, when it is packaged into the jar (Dockerfile). It holds no data.
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/assets/**", "/favicon.png",
                                "/apple-touch-icon.png").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint((request, response, ex) ->
                                writeProblem(objectMapper, response, HttpStatus.UNAUTHORIZED, "Unauthorized",
                                        "A valid bearer token is required")))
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

    @Bean
    SecretKey jwtSigningKey(OrchestrixProperties properties) {
        byte[] bytes = properties.security().jwtSecret().getBytes(StandardCharsets.UTF_8);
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
