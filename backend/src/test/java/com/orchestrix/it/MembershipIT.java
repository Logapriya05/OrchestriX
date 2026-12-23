package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.MembershipService;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Registration, workspaces and members. Each test registers its own people, so the demo accounts stay as they are. */
@AutoConfigureMockMvc
class MembershipIT extends IntegrationTestBase {

    private static final String PASSWORD = "a long enough password";
    private static int client = 0;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired MembershipService memberships;

    record Person(long id, String token, long workspace, String email) {
    }

    private MockHttpServletRequestBuilder register(String email, String password, String address) {
        return post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).with(r -> {
            r.setRemoteAddr(address);
            return r;
        }).content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\",\"displayName\":\"Test Person\"}");
    }

    private Person person(String name) throws Exception {
        String email = name + "-" + System.nanoTime() + "@example.com";
        mvc.perform(register(email, PASSWORD, "10.1.0." + ++client)).andExpect(status().isCreated());
        JsonNode login = mapper.readTree(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email.toUpperCase() + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode workspace = login.at("/user/workspaces/0");
        assertThat(workspace.path("role").asText()).isEqualTo("ADMIN");
        return new Person(login.at("/user/id").asLong(), login.path("token").asText(), workspace.path("id").asLong(), email);
    }

    private MockHttpServletRequestBuilder as(Person person, long workspace, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer " + person.token()).header("X-Workspace-Id", workspace)
                .contentType(MediaType.APPLICATION_JSON);
    }

    private MockHttpServletRequestBuilder add(Person admin, Person other, String role) {
        return as(admin, admin.workspace(), post("/api/v1/members"))
                .content("{\"email\":\"" + other.email() + "\",\"role\":\"" + role + "\"}");
    }

    @Test
    void registeringGivesAnAccountAndAWorkspaceOfItsOwn() throws Exception {
        Person person = person("new");
        mvc.perform(as(person, person.workspace(), get("/api/v1/workflows"))).andExpect(status().isOk());
        mvc.perform(as(person, 1, get("/api/v1/workflows"))).andExpect(status().isForbidden());

        mvc.perform(register(person.email().toUpperCase(), PASSWORD, "10.2.0.1")).andExpect(status().isConflict());
        mvc.perform(register("short@example.com", "short", "10.2.0.1")).andExpect(status().isBadRequest());
        mvc.perform(register("long@example.com", "\u00e9".repeat(40), "10.2.0.1")).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, person.id()))
                .startsWith("$2").doesNotContain(PASSWORD);
    }

    @Test
    void registrationIsLimitedPerAddress() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(register("admin@demo.local", PASSWORD, "10.3.0.1")).andExpect(status().isConflict());
        }
        mvc.perform(register("admin@demo.local", PASSWORD, "10.3.0.1")).andExpect(status().isTooManyRequests());
    }

    @Test
    void anAdminManagesMembersAndEveryChangeIsAudited() throws Exception {
        Person admin = person("admin");
        Person other = person("other");
        long ws = admin.workspace();
        mvc.perform(add(admin, other, "MEMBER")).andExpect(status().isNoContent());
        mvc.perform(add(admin, other, "MEMBER")).andExpect(status().isConflict());
        mvc.perform(as(other, ws, get("/api/v1/members"))).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));

        // A member cannot promote themself or remove anyone.
        mvc.perform(as(other, ws, patch("/api/v1/members/" + other.id())).content("{\"role\":\"ADMIN\"}")).andExpect(status().isForbidden());
        mvc.perform(as(other, ws, delete("/api/v1/members/" + admin.id()))).andExpect(status().isForbidden());

        mvc.perform(as(admin, ws, patch("/api/v1/members/" + other.id())).content("{\"role\":\"OPERATOR\"}")).andExpect(status().isNoContent());
        mvc.perform(as(admin, ws, delete("/api/v1/members/" + other.id()))).andExpect(status().isNoContent());
        mvc.perform(as(other, ws, get("/api/v1/members"))).andExpect(status().isForbidden()); // same token, access gone

        assertThat(jdbc.queryForList("SELECT action FROM audit_events WHERE workspace_id = ? ORDER BY id", String.class, ws))
                .containsExactly("WORKSPACE_CREATED", "MEMBER_ADDED", "MEMBER_ROLE_CHANGED", "MEMBER_REMOVED");
    }

    @Test
    void anAdminOfOneWorkspaceCannotTouchAnother() throws Exception {
        Person a = person("a");
        Person b = person("b");
        mvc.perform(as(a, b.workspace(), get("/api/v1/members"))).andExpect(status().isForbidden());
        mvc.perform(as(a, a.workspace(), delete("/api/v1/members/" + b.id()))).andExpect(status().isNotFound());
    }

    @Test
    void theLastAdminCannotLeaveOrStepDown() throws Exception {
        Person admin = person("last");
        mvc.perform(as(admin, admin.workspace(), delete("/api/v1/members/" + admin.id()))).andExpect(status().isConflict());
        mvc.perform(as(admin, admin.workspace(), patch("/api/v1/members/" + admin.id())).content("{\"role\":\"MEMBER\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void twoAdminsRemovingEachOtherAtOnceLeaveOne() throws Exception {
        Person a = person("race-a");
        Person b = person("race-b");
        mvc.perform(add(a, b, "ADMIN")).andExpect(status().isNoContent());
        WorkspaceContext asA = new WorkspaceContext(a.workspace(), a.id(), WorkspaceRole.ADMIN);
        WorkspaceContext asB = new WorkspaceContext(a.workspace(), b.id(), WorkspaceRole.ADMIN);
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> first = pool.submit(removal(go, asA, b.id()));
            Future<Boolean> second = pool.submit(removal(go, asB, a.id()));
            go.countDown();
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workspace_members WHERE workspace_id = ? AND role = 'ADMIN'",
                Long.class, a.workspace())).isEqualTo(1);
    }

    private Callable<Boolean> removal(CountDownLatch go, WorkspaceContext admin, long target) {
        return () -> {
            go.await();
            try {
                memberships.remove(admin, target);
                return true;
            } catch (ApiException refused) {
                return false;
            }
        };
    }
}
