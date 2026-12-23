package com.orchestrix.identity.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.orchestrix.common.config.OrchestrixProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;

class JwtSigningKeyTest {

    private final SecurityConfig config = new SecurityConfig();

    @Test
    void aTokenForgedWithAKeyFromTheRepositoryIsRejected() {
        for (String published : SecurityConfig.PUBLIC_SECRETS) {
            String forged = token(new SecretKeySpec(published.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));

            assertThatThrownBy(() -> config.jwtDecoder(keyFor(published)).decode(forged)).isInstanceOf(JwtException.class);
        }
    }

    @Test
    void aRandomKeyIsStableWithinOneStartAndDifferentInTheNext() {
        String published = SecurityConfig.PUBLIC_SECRETS.iterator().next();
        SecretKey firstStart = keyFor(published);
        SecretKey secondStart = keyFor(published);
        String token = token(firstStart);

        assertThat(config.jwtDecoder(firstStart).decode(token).getSubject()).isEqualTo("1");
        assertThatThrownBy(() -> config.jwtDecoder(secondStart).decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void aPrivateSecretIsUsedAsGivenSoNodesAcceptEachOthersTokens() {
        String secret = "a-private-secret-that-is-long-enough-123";

        assertThat(config.jwtDecoder(keyFor(secret)).decode(token(keyFor(secret))).getSubject()).isEqualTo("1");
    }

    @Test
    void aShortSecretStopsTheStart() {
        assertThatThrownBy(() -> keyFor("too-short")).isInstanceOf(IllegalStateException.class);
    }

    /** If someone changes a published value, the list in SecurityConfig must change with it. */
    @Test
    void everySecretPublishedInTheRepositoryIsOnTheList() throws Exception {
        assertThat(SecurityConfig.PUBLIC_SECRETS).containsExactlyInAnyOrder(
                find(Path.of("src/main/resources/application.yml"), "ORCHESTRIX_JWT_SECRET:([^}]+)}"),
                find(Path.of("../.env.example"), "(?m)^ORCHESTRIX_JWT_SECRET=(\\S+)"));
    }

    private SecretKey keyFor(String secret) {
        OrchestrixProperties properties = mock(OrchestrixProperties.class);
        when(properties.security()).thenReturn(new OrchestrixProperties.Security(secret, 480, false));
        return config.jwtSigningKey(properties);
    }

    private String token(SecretKey key) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().subject("1").issuedAt(now).expiresAt(now.plusSeconds(60)).build();
        return config.jwtEncoder(key)
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private static String find(Path file, String pattern) throws Exception {
        Matcher matcher = Pattern.compile(pattern).matcher(Files.readString(file));
        assertThat(matcher.find()).as(pattern + " in " + file).isTrue();
        return matcher.group(1);
    }
}
