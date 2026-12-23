package com.orchestrix.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orchestrix.identity.domain.WorkspaceRole;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolCredentialsTest {

    private static ToolRegistry registryOfAToolThatNeeds(Map<String, String> credentials) {
        ToolDefinition definition = new ToolDefinition("test.tool", 1, "Test", WorkspaceRole.MEMBER, false,
                Duration.ofSeconds(1), true, 0, ToolOutput.result(ToolOutput.Type.TEXT, "Result"), Map.of(),
                credentials, ToolAudit.NONE);
        return new ToolRegistry(List.of(new ToolHandler() {
            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public List<String> validateParams(Map<String, Object> params) {
                return List.of();
            }

            @Override
            public Map<String, Object> execute(ToolContext context) {
                return Map.of("result", "ok");
            }
        }));
    }

    private static ToolSettings given(Map<String, String> credentials) {
        return new ToolSettings(Map.of("test.tool", credentials));
    }

    @Test
    void aMissingCredentialStopsTheServerAndNamesTheVariableToSet() {
        ToolRegistry tools = registryOfAToolThatNeeds(Map.of("api-key", "MY_KEY"));
        assertThatThrownBy(() -> new ToolCredentials(given(Map.of("api-key", " ")), tools))
                .hasMessageContaining("MY_KEY is not set");
    }

    @Test
    void aToolCannotBeGivenMoreThanItDeclares() {
        assertThatThrownBy(() -> new ToolCredentials(given(Map.of("api-key", "secret")), registryOfAToolThatNeeds(Map.of())))
                .hasMessageContaining("does not declare").hasMessageNotContaining("secret");
    }

    @Test
    void secretsAreNeverPrinted() {
        Map<String, String> secret = Map.of("api-key", "secret");
        assertThat(given(secret).toString()).contains("test.tool").doesNotContain("secret");
        assertThat(new ToolContext(1L, "1:t", 1, Map.of(), Map.of(), secret).toString()).doesNotContain("secret");
    }
}
