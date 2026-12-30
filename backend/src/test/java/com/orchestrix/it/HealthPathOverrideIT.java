package com.orchestrix.it;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * CVE-2026-59413: a "path" parameter must not replace the health address that the security rules checked.
 * Details are switched on here and a group exists that is not public, so show-details: never cannot hide a bypass.
 * ThreatModelIT checks the shipped settings.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "management.endpoint.health.show-details=always",
        "management.endpoint.health.group.internal.include=db"
})
class HealthPathOverrideIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;

    @ParameterizedTest
    @ValueSource(strings = {
            "/actuator/health/liveness?path=db",
            "/actuator/health/readiness?path=diskSpace",
            "/actuator/health/liveness?path=internal",
            "/actuator/health/liveness?path=readiness",
            "/actuator/health/liveness?path=",
            "/actuator/health/liveness?path=readiness,db",
            "/actuator/health/liveness?%70ath=db",
            "/actuator/health/liveness?path=a/b",
            "/actuator/health?path=db"
    })
    void aPathParameterIsDenied(String address) throws Exception {
        mvc.perform(get(URI.create(address))).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("A valid bearer token is required"))
                .andExpect(jsonPath("$.components").doesNotExist()).andExpect(jsonPath("$.details").doesNotExist());
        mvc.perform(get(URI.create(address)).header("Authorization", "Bearer " + token())).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access denied"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness",
            "/actuator/health/liveness?t=1",
            "/actuator/health/readiness?t=1"
    })
    void ordinaryChecksStayPublic(String address) throws Exception {
        mvc.perform(get(URI.create(address))).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }

    /** The signed-in answers also show that there is something to protect in this setup. */
    @Test
    void directComponentAndGroupAddressesNeedAToken() throws Exception {
        String token = token();
        for (String address : new String[] {"/actuator/health/db", "/actuator/health/diskSpace", "/actuator/health/internal"}) {
            mvc.perform(get(address)).andExpect(status().isUnauthorized());
            mvc.perform(get(address).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        }
        mvc.perform(get("/actuator/health/db").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.details.database").value("PostgreSQL"));
    }

    private String token() throws Exception {
        String body = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"member@demo.local\",\"password\":\"orchestrix-demo\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }
}
