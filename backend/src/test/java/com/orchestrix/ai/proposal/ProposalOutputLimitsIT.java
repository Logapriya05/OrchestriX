package com.orchestrix.ai.proposal;

import static org.assertj.core.api.Assertions.assertThat;

import com.orchestrix.it.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * What a misbehaving model can return, fed straight into the interpreter (in this package because
 * interpret() is package-private). Model output is untrusted input: none of these become a
 * reviewable proposal.
 */
class ProposalOutputLimitsIT extends IntegrationTestBase {

    @Autowired ProposalService proposals;

    @Test
    void oversizedOutputIsRejectedWithoutParsing() {
        String huge = "{\"name\":\"x\",\"workflow\":{\"schemaVersion\":1,\"tasks\":[]},\"pad\":\"" + "a".repeat(40_000) + "\"}";

        assertThat(proposals.interpret(ADMIN, huge).errorCategory()).isEqualTo("OUTPUT_TOO_LARGE");
    }

    @Test
    void extraFieldsInTheWorkflowAreRejectedNotIgnored() {
        String sneaky = """
                {"name":"x","workflow":{"schemaVersion":1,"status":"PUBLISHED","tasks":[
                  {"id":"a","type":"text.transform","params":{"operation":"TRIM","text":"x"}}]}}""";

        var outcome = proposals.interpret(ADMIN, sneaky);
        assertThat(outcome.status()).isEqualTo(WorkflowProposal.Status.FAILED);
        assertThat(outcome.errorCategory()).isEqualTo("SCHEMA_MISMATCH");
    }

    @Test
    void nonJsonAndWrongShapesAreMalformed() {
        assertThat(proposals.interpret(ADMIN, "Sure! Here is your workflow:").errorCategory()).isEqualTo("MALFORMED_OUTPUT");
        assertThat(proposals.interpret(ADMIN, "[1,2,3]").errorCategory()).isEqualTo("MALFORMED_OUTPUT");
        assertThat(proposals.interpret(ADMIN, null).errorCategory()).isEqualTo("MALFORMED_OUTPUT");
    }
}
