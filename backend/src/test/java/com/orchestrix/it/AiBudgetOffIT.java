package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.orchestrix.ai.gateway.AiCompletion;
import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.proposal.ProposalService;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** A budget of 0 means no budget: nothing is refused, but every call is still written down before it starts. */
@TestPropertySource(properties = "orchestrix.ai.daily-budget-usd=0")
class AiBudgetOffIT extends IntegrationTestBase {

    @MockitoBean AiGateway gateway;
    @Autowired ProposalService proposals;

    @Test
    void nothingIsRefusedAndCallsAreStillRecorded() throws Exception {
        when(gateway.providerName()).thenReturn("test");
        when(gateway.modelName()).thenReturn("test-model");
        when(gateway.maxCostUsd(any())).thenReturn(new BigDecimal("900"));
        when(gateway.complete(any())).thenAnswer(call -> {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_requests WHERE status = 'PENDING'", Long.class)).isEqualTo(1);
            return new AiCompletion("{}", 1, 1, "test-model", new BigDecimal("500"));
        });

        for (int i = 0; i < 3; i++) {
            assertThat(proposals.create(ADMIN, "add 2 and 3").aiCall().status()).isEqualTo("SUCCESS");
        }

        assertThat(jdbc.queryForObject("SELECT sum(estimated_cost) FROM ai_requests WHERE status = 'SUCCESS'", BigDecimal.class))
                .isEqualByComparingTo("1500");
    }
}
