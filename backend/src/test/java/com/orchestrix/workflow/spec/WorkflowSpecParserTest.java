package com.orchestrix.workflow.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orchestrix.TestTools;
import org.junit.jupiter.api.Test;

class WorkflowSpecParserTest {

    private final WorkflowSpecParser parser = new WorkflowSpecParser(TestTools.mapper());

    @Test
    void parsesValidDefinition() {
        WorkflowSpec spec = parser.parse("""
                {"schemaVersion":1,"tasks":[{"id":"a","type":"text.transform","params":{"operation":"TRIM","text":" x "}}]}""");
        assertThat(spec.tasks()).hasSize(1);
        assertThat(spec.tasks().get(0).maxAttemptsOrDefault()).isEqualTo(3);
    }

    @Test
    void rejectsUnknownFieldsBecauseInputMayComeFromAModel() {
        assertThatThrownBy(() -> parser.parse("""
                {"schemaVersion":1,"tasks":[],"runAsAdmin":true}"""))
                .isInstanceOf(WorkflowSpecParser.WorkflowSpecParseException.class)
                .hasMessageContaining("runAsAdmin");
    }

    @Test
    void rejectsMalformedJsonAndNonObjects() {
        assertThatThrownBy(() -> parser.parse("{\"tasks\": [")).hasMessageContaining("not valid JSON");
        assertThatThrownBy(() -> parser.parse("[1,2]")).hasMessageContaining("must be a JSON object");
    }

    @Test
    void omitsNullsWhenSerializing() {
        String json = parser.toJson(parser.parse("{\"schemaVersion\":1,\"tasks\":[{\"id\":\"a\",\"type\":\"x\"}]}"));
        assertThat(json).doesNotContain("null");
    }
}
