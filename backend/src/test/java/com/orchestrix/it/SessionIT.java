package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.orchestrix.execution.RetentionJob;
import com.orchestrix.identity.domain.User;
import com.orchestrix.identity.domain.UserRepository;
import com.orchestrix.identity.security.TokenService;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A correctly signed token that has not expired stops working when its session ends (ADR-052). */
@AutoConfigureMockMvc
class SessionIT extends IntegrationTestBase {

    private static final String MEMBER_EMAIL = "member@demo.local";
    private static final String CHANGE_PASSWORD = "UPDATE users SET password_hash = password_hash || '' || ? WHERE email = ?";

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired TokenService tokens;
    @Autowired JwtEncoder encoder;
    @Autowired RetentionJob retention;
    @Autowired PlatformTransactionManager transactionManager;

    private String login(String email) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.token");
    }

    private int answer(String token) throws Exception {
        return mvc.perform(get("/api/v1/workflows").header("Authorization", "Bearer " + token).header("X-Workspace-Id", "1"))
                .andReturn().getResponse().getStatus();
    }

    private int logout(String token) throws Exception {
        return mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    @AfterEach
    void restoreTheAccount() {
        jdbc.update("UPDATE users SET status = 'ACTIVE', password_hash = rtrim(password_hash, '!') WHERE email = ?", MEMBER_EMAIL);
    }

    @Test
    void signingOutEndsThatSessionAndNoOther() throws Exception {
        String laptop = login(MEMBER_EMAIL);
        String phone = login(MEMBER_EMAIL);

        assertThat(logout(laptop)).isEqualTo(204);

        assertThat(answer(laptop)).isEqualTo(401);
        assertThat(logout(laptop)).isEqualTo(401);
        assertThat(answer(phone)).isEqualTo(200);
    }

    @Test
    void anEndedTokenDoesNotCloseThePublicAddresses() throws Exception {
        String token = login(MEMBER_EMAIL);
        logout(token);
        mvc.perform(get("/api/v1/auth/options").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
    }

    @Test
    void disablingAnAccountEndsItsSessionsForGood() throws Exception {
        String token = login(MEMBER_EMAIL);
        String other = login("admin@demo.local");

        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE email = ?", MEMBER_EMAIL);
        assertThat(answer(token)).isEqualTo(401);
        jdbc.update("UPDATE users SET status = 'ACTIVE' WHERE email = ?", MEMBER_EMAIL);

        assertThat(answer(token)).as("enabling the account again does not bring the old session back").isEqualTo(401);
        assertThat(answer(other)).isEqualTo(200);
    }

    @Test
    void aNewPasswordEndsEverySessionAndOtherChangesDoNot() throws Exception {
        String token = login(MEMBER_EMAIL);
        jdbc.update("UPDATE users SET display_name = display_name WHERE email = ?", MEMBER_EMAIL);
        assertThat(answer(token)).isEqualTo(200);

        jdbc.update(CHANGE_PASSWORD, "!", MEMBER_EMAIL);

        assertThat(answer(token)).isEqualTo(401);
    }

    @Test
    void aSignInThatPassedTheOldPasswordGetsNoSessionAfterTheChange() {
        User read = users.findByEmail(MEMBER_EMAIL).orElseThrow();
        jdbc.update(CHANGE_PASSWORD, "!", MEMBER_EMAIL);
        assertThat(tokens.issue(read)).isEmpty();
    }

    @Test
    void aSignInWaitsForAPasswordChangeThatIsInProgress() throws Exception {
        User read = users.findByEmail(MEMBER_EMAIL).orElseThrow();
        CompletableFuture<Boolean> signIn = new CompletableFuture<>();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbc.update(CHANGE_PASSWORD, "!", MEMBER_EMAIL);
            CompletableFuture.runAsync(() -> signIn.complete(tokens.issue(read).isPresent()));
            assertThat(signIn.copy().completeOnTimeout(null, 500, TimeUnit.MILLISECONDS).join()).as("still waiting").isNull();
        });
        assertThat(signIn.get(10, TimeUnit.SECONDS)).isFalse();
    }

    @Test
    void aSignedTokenWithoutASessionOrWithSomebodyElsesIsRefused() throws Exception {
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().issuer("orchestrix").subject("1").issuedAt(now).expiresAt(now.plusSeconds(60));
        assertThat(answer(sign(claims.build()))).as("a token from before sessions existed").isEqualTo(401);
        assertThat(answer(sign(claims.id(UUID.randomUUID().toString()).build()))).isEqualTo(401);

        login(MEMBER_EMAIL);
        String membersSession = jdbc.queryForObject("SELECT id::text FROM user_sessions WHERE user_id = 2 LIMIT 1", String.class);
        assertThat(answer(sign(claims.id(membersSession).build()))).isEqualTo(401);
    }

    private String sign(JwtClaimsSet claims) {
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    @Test
    void retentionDeletesOnlyExpiredSessions() throws Exception {
        String token = login(MEMBER_EMAIL);
        jdbc.update("INSERT INTO user_sessions (id, user_id, expires_at) VALUES (gen_random_uuid(), 1, now() - interval '1 second')");

        retention.purge();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_sessions WHERE expires_at < now()", Long.class)).isZero();
        assertThat(answer(token)).isEqualTo(200);
    }
}
