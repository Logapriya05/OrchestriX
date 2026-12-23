package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.common.api.ApiException;
import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** A model call that takes too long is stopped, and still counts against the budget. */
@TestPropertySource(properties = {"orchestrix.ai.timeout-ms=200", "orchestrix.ai.daily-budget-usd=0.50"})
class AiTimeoutIT extends IntegrationTestBase {

    @MockitoBean AiGateway gateway;
    @Autowired ProposalService proposals;

    @Test
    void aCallThatTimesOutIsCancelledAndCountedAtItsHighestCost() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        when(gateway.providerName()).thenReturn("test");
        when(gateway.modelName()).thenReturn("test-model");
        when(gateway.maxCostUsd(any())).thenReturn(new BigDecimal("0.50"));
        when(gateway.complete(any())).thenAnswer(call -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                stopped.countDown();
            }
            return null;
        });

        ProposalDto proposal = proposals.create(ADMIN, "add 2 and 3");

        assertThat(proposal.errorCategory()).isEqualTo("TIMEOUT");
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(jdbc.queryForObject("SELECT estimated_cost FROM ai_requests", BigDecimal.class)).isEqualByComparingTo("0.50");
        assertThatThrownBy(() -> proposals.create(ADMIN, "add 2 and 3"))
                .isInstanceOf(ApiException.class).hasMessageContaining("AI budget");
    }
}
