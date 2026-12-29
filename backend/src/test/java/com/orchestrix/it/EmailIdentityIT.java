package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.MembershipService;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.User;
import com.orchestrix.identity.domain.UserRepository;
import com.orchestrix.identity.domain.WorkspaceRole;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

/**
 * Sign-in, the sign-in limit, registration and adding a member agree on which account an email means. The
 * characters to try are not listed here: they are worked out from the real database, so the test covers all of them.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "orchestrix.security.login.max-failures-per-account=1",
        "orchestrix.security.login.max-failures-per-ip=20"
})
class EmailIdentityIT extends IntegrationTestBase {

    private static final String PASSWORD = "synthetic-password";
    private static int counter;
    private static List<Pair> pairs;

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired MembershipService memberships;
    @Autowired PasswordEncoder passwords;

    private String hash;

    /** Two letters whose upper or lower case is related; {@code stored} is as an account keeps it. */
    private record Pair(String stored, String other) {
    }

    @BeforeEach
    void prepare() {
        hash = passwords.encode(PASSWORD);
        if (pairs == null) {
            pairs = findPairs(jdbc);
        }
        assertThat(pairs).as("character pairs to try").hasSizeGreaterThan(20);
    }

    private static List<Pair> findPairs(JdbcTemplate jdbc) {
        Map<String, String> upper = new TreeMap<>();
        jdbc.query("""
                SELECT chr(cp) AS c, upper(chr(cp)) AS u FROM generate_series(33, 1114111) cp
                WHERE cp NOT BETWEEN 55296 AND 57343 AND (upper(chr(cp)) <> chr(cp) OR lower(chr(cp)) <> chr(cp))""",
                row -> {
                    upper.put(row.getString("c"), row.getString("u"));
                });
        List<Pair> result = new ArrayList<>();
        for (String stored : upper.keySet()) {
            if (!stored.toLowerCase(Locale.ROOT).equals(stored)) {
                continue;
            }
            for (String other : upper.keySet()) {
                boolean sameInJava = other.toLowerCase(Locale.ROOT).equals(stored);
                boolean sameInDatabase = upper.get(other).equals(upper.get(stored));
                if (!other.equals(stored) && sameInJava != sameInDatabase) {
                    result.add(new Pair(stored, other));
                }
            }
        }
        return result;
    }

    private static String newIp() {
        counter++;
        return "10.60." + counter / 250 + "." + (1 + counter % 250);
    }

    private static String address(int account, String character) {
        return "p" + account + "x" + character + "y@identity.test";
    }

    private User store(String email) {
        return users.saveAndFlush(new User(email, hash, "Test Person"));
    }

    private MockHttpServletResponse signIn(String email, String password, String ip) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).characterEncoding("UTF-8")
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                })).andReturn().getResponse();
    }

    private int status(String email, String password) throws Exception {
        return signIn(email, password, newIp()).getStatus();
    }

    @Test
    void signInAndItsLimitMeanTheSameAccount() throws Exception {
        int signedIn = 0;
        for (Pair pair : pairs) {
            int account = ++counter;
            store(address(account, pair.stored()));
            assertThat(status(address(account, pair.stored()), "wrong")).isEqualTo(401);
            assertThat(status(address(account, pair.stored()), PASSWORD)).as("the account is blocked").isEqualTo(429);
            if (status(address(account, pair.other()), PASSWORD) == 200) {
                signedIn++;
            }
        }
        assertThat(signedIn).as("accounts where the two disagree").isZero();
    }

    @Test
    void everyAccountIsFoundByTheSpellingItRegisteredWith() throws Exception {
        int notFound = 0;
        for (Pair pair : pairs) {
            String email = address(++counter, pair.other());
            store(email);
            if (status(email, PASSWORD) != 200) {
                notFound++;
            }
        }
        assertThat(notFound).as("accounts not found by their own address").isZero();
    }

    @Test
    void registrationStillRefusesEveryNearDuplicate() {
        int accepted = 0;
        for (Pair pair : pairs) {
            int account = ++counter;
            store(address(account, pair.stored()));
            try {
                memberships.register(address(account, pair.other()), PASSWORD, "Test Person");
                accepted++;
            } catch (ApiException e) {
                assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
            }
        }
        assertThat(accepted).isZero();
    }

    @Test
    void storedAddressesThatAreNearDuplicatesEachKeepTheirOwnAccount() throws Exception {
        Pair pair = pairs.stream().filter(p -> p.other().toLowerCase(Locale.ROOT).equals(p.other())).findFirst().orElseThrow();
        int account = ++counter;
        User first = store(address(account, pair.stored()));
        User second = store(address(account, pair.other()));
        for (User user : List.of(first, second)) {
            MockHttpServletResponse answer = signIn(user.getEmail(), PASSWORD, newIp());
            assertThat(answer.getStatus()).isEqualTo(200);
            assertThat(answer.getContentAsString()).contains("\"id\":" + user.getId() + ",");
        }
    }

    @Test
    void aRegisteredPersonSignsInWhateverTheCaseAndSurroundingSpaces() throws Exception {
        String email = "Case.Person" + ++counter + "@Identity.Test";
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).content(
                "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\",\"displayName\":\"Test Person\"}"))
                .andExpect(MockMvcResultMatchers.status().isCreated());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ?", Integer.class, email.toLowerCase(Locale.ROOT)))
                .isEqualTo(1);
        for (String typed : List.of(email, email.toLowerCase(Locale.ROOT), email.toUpperCase(Locale.ROOT), "  " + email + " ")) {
            assertThat(status(typed, PASSWORD)).isEqualTo(200);
        }
        assertThat(status(email, "wrong")).isEqualTo(401);
        assertThat(status(email.toUpperCase(Locale.ROOT), PASSWORD)).as("same counter").isEqualTo(429);
    }

    @Test
    void differentAddressesHaveTheirOwnAccountAndCounter() throws Exception {
        String composed = "ren\u00e9" + ++counter + "@identity.test";
        String decomposed = "rene\u0301" + counter + "@identity.test";
        memberships.register(composed, PASSWORD, "Test Person");
        memberships.register(decomposed, PASSWORD, "Test Person");
        assertThat(status(composed, "wrong")).isEqualTo(401);
        assertThat(status(composed, PASSWORD)).isEqualTo(429);
        assertThat(status(decomposed, PASSWORD)).isEqualTo(200);
    }

    @Test
    void aWrongPasswordAnUnknownEmailAndADisabledAccountGetTheSameAnswer() throws Exception {
        String known = address(++counter, "k");
        String disabled = address(++counter, "k");
        store(known);
        store(disabled);
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE email = ?", disabled);
        Map<String, String> attempts = new HashMap<>(Map.of(known, "wrong", address(++counter, "k"), PASSWORD, disabled, PASSWORD));
        for (Map.Entry<String, String> attempt : attempts.entrySet()) {
            MockHttpServletResponse answer = signIn(attempt.getKey(), attempt.getValue(), newIp());
            assertThat(answer.getStatus()).isEqualTo(401);
            assertThat(answer.getContentAsString()).contains("Invalid email or password");
        }
    }

    @Test
    void theLimitPerIpCountsEverySpelling() throws Exception {
        String ip = newIp();
        int account = ++counter;
        store(address(account, "k"));
        for (int i = 0; i < 20; i++) {
            assertThat(signIn(address(account, pairs.get(i).stored() + i), "wrong", ip).getStatus()).isEqualTo(401);
        }
        assertThat(signIn(address(account, "k"), PASSWORD, ip).getStatus()).isEqualTo(429);
        assertThat(signIn(address(account, "k"), PASSWORD, newIp()).getStatus()).isEqualTo(200);
    }

    @Test
    void addingAMemberFindsTheSameAccountAsSignIn() {
        String adminEmail = address(++counter, "admin");
        memberships.register(adminEmail, PASSWORD, "Test Admin");
        Long adminId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, adminEmail);
        Long workspace = jdbc.queryForObject("SELECT workspace_id FROM workspace_members WHERE user_id = ?", Long.class, adminId);
        WorkspaceContext admin = new WorkspaceContext(workspace, adminId, WorkspaceRole.ADMIN);

        Pair pair = pairs.stream().filter(p -> p.other().toLowerCase(Locale.ROOT).equals(p.other())).findFirst().orElseThrow();
        int account = ++counter;
        User person = store(address(account, pair.stored()));
        assertThatThrownBy(() -> memberships.add(admin, address(account, pair.other()), WorkspaceRole.MEMBER))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        memberships.add(admin, " " + address(account, pair.stored()).replace("identity", "IDENTITY") + " ", WorkspaceRole.MEMBER);
        assertThat(memberships.list(admin)).extracting(MembershipService.MemberDto::userId).containsExactly(adminId, person.getId());
    }
}
