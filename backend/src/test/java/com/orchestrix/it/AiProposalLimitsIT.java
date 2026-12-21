package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.common.api.ApiException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

/** Per-workspace AI rate limit and per-request usage tracking, with the fake provider. */
@TestPropertySource(properties = "orchestrix.ai.rate-limit-per-minute=2")
class AiProposalLimitsIT extends IntegrationTestBase {

    @Autowired
    ProposalService proposals;

    @Test
    void thirdCallInAMinuteIsRejectedWith429AndOtherWorkspacesAreUnaffected() {
        proposals.create(ADMIN, "add 2 and 3");
        proposals.create(MEMBER, "add 4 and 5");

        assertThatThrownBy(() -> proposals.create(ADMIN, "add 6 and 7"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_requests WHERE workspace_id = 1", Long.class))
                .as("a rejected call never reaches the provider").isEqualTo(2);

        proposals.create(OUTSIDER, "add 1 and 1");

        var row = jdbc.queryForMap("SELECT provider, model, input_tokens, output_tokens, latency_ms, estimated_cost "
                + "FROM ai_requests WHERE workspace_id = 2");
        assertThat(row.get("provider")).isEqualTo("fake");
        assertThat(row.get("model")).isEqualTo("fake-deterministic-v1");
        assertThat((Integer) row.get("input_tokens")).isPositive();
        assertThat((Integer) row.get("output_tokens")).isPositive();
        assertThat((BigDecimal) row.get("estimated_cost")).isEqualByComparingTo("0");
    }
}
