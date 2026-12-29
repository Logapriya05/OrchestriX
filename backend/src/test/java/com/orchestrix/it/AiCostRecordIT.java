package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.orchestrix.ai.gateway.AiCompletion;
import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.ai.proposal.WorkflowProposalRepository;
import com.orchestrix.common.api.ApiException;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** A model call that was made is always recorded and counted, whatever happens to its proposal. */
@TestPropertySource(properties = "orchestrix.ai.daily-budget-usd=0.50")
class AiCostRecordIT extends IntegrationTestBase {

    private static final String VALID = """
            {"name":"Shout","workflow":{"schemaVersion":1,"tasks":[
              {"id":"a","type":"text.transform","params":{"operation":"UPPERCASE","text":"hi"}}]}}""";

    @MockitoBean AiGateway gateway;
    @MockitoSpyBean WorkflowProposalRepository proposalRows;
    @Autowired ProposalService proposals;

    @BeforeEach
    void provider() {
        when(gateway.providerName()).thenReturn("test");
        when(gateway.modelName()).thenReturn("test-model");
        when(gateway.maxCostUsd(any())).thenReturn(new BigDecimal("0.50"));
    }

    private void modelAnswers(String text) throws Exception {
        when(gateway.complete(any())).thenReturn(new AiCompletion(text, 100, 50, "test-model", new BigDecimal("0.50")));
    }

    private void assertTheCallIsRecorded() {
        var row = jdbc.queryForMap("SELECT status, input_tokens, output_tokens, estimated_cost FROM ai_requests");
        assertThat(row).containsEntry("status", "SUCCESS").containsEntry("input_tokens", 100).containsEntry("output_tokens", 50);
        assertThat((BigDecimal) row.get("estimated_cost")).isEqualByComparingTo("0.50");
    }

    @Test
    void aProposalThatCannotBeSavedStillCountsAgainstTheBudget() throws Exception {
        modelAnswers(VALID);
        doThrow(new DataIntegrityViolationException("proposal refused")).when(proposalRows).save(any());

        assertThatThrownBy(() -> proposals.create(ADMIN, "shout hi")).isInstanceOf(DataIntegrityViolationException.class);

        assertTheCallIsRecorded();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_proposals", Long.class)).isZero();
        assertThatThrownBy(() -> proposals.create(ADMIN, "shout hi"))
                .isInstanceOf(ApiException.class).hasMessageContaining("AI budget");
        verify(gateway, times(1)).complete(any());
    }

    /** Placeholder NUL: in the name, in a parameter, and in an unknown field whose name ends up in an error message. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"name\":\"Sh<NUL>out\",\"workflow\":{\"schemaVersion\":1,\"tasks\":[]}}",
            "{\"name\":\"x\",\"workflow\":{\"schemaVersion\":1,\"tasks\":[{\"id\":\"a\",\"type\":\"text.transform\","
                    + "\"params\":{\"operation\":\"TRIM\",\"text\":\"h<NUL>i\"}}]}}",
            "{\"name\":\"x\",\"workflow\":{\"schemaVersion\":1,\"tasks\":[],\"su<NUL>do\":true}}"})
    void aModelAnswerWithNulBecomesAFailedProposalAndIsRecorded(String answer) throws Exception {
        modelAnswers(answer.replace("<NUL>", "\\u0000"));

        ProposalDto proposal = proposals.create(ADMIN, "shout hi");

        assertThat(proposal.status()).isEqualTo("FAILED");
        assertThat(proposal.errorCategory()).isEqualTo("MALFORMED_OUTPUT");
        assertThat(proposal.workflow()).isNull();
        assertTheCallIsRecorded();
    }

    @Test
    void aSavedProposalPointsToItsCall() throws Exception {
        modelAnswers(VALID);

        ProposalDto proposal = proposals.create(ADMIN, "shout hi");

        assertThat(proposal.status()).isEqualTo("PENDING_REVIEW");
        assertThat(proposal.aiCall().estimatedCost()).isEqualByComparingTo("0.50");
        assertTheCallIsRecorded();
        assertThat(jdbc.queryForObject("SELECT p.ai_request_id = r.id FROM workflow_proposals p, ai_requests r", Boolean.class)).isTrue();
    }
}
