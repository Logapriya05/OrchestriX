package com.orchestrix.ai.proposal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.orchestrix.ai.gateway.AiCompletion;
import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.gateway.AiPrompt;
import com.orchestrix.ai.gateway.AiProviderException;
import com.orchestrix.ai.gateway.AiProviderException.Category;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.domain.WorkspaceRepository;
import com.orchestrix.it.IntegrationTestBase;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * The daily AI budget under parallel calls (ADR-048): budget 1.00, every call may cost up to 0.30. No test relies
 * on lucky timing. Calls stay inside the stub provider until the others have been decided, or a test transaction
 * holds the workspace row until PostgreSQL itself reports who is waiting for it.
 */
@Timeout(120)
@TestPropertySource(properties = {"orchestrix.ai.daily-budget-usd=1.00", "orchestrix.ai.timeout-ms=60000"})
class AiBudgetIT extends IntegrationTestBase {

    private static final BigDecimal BUDGET = new BigDecimal("1.00");
    private static final BigDecimal HIGHEST = new BigDecimal("0.30");
    private static final AiPrompt PROMPT = new AiPrompt("v1", "rules", "goal");
    private static final String USED_UP = "resets at 00:00 UTC";
    private static final String STILL_RUNNING = "still running";

    @TestConfiguration
    static class AdjustableClock {
        static final AtomicReference<Instant> FIXED = new AtomicReference<>();

        @Bean
        @Primary
        Clock testClock() {
            return new Clock() {
                @Override
                public Instant instant() {
                    return Optional.ofNullable(FIXED.get()).orElseGet(Instant::now);
                }

                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }
            };
        }
    }

    @MockitoBean AiGateway gateway;
    @MockitoSpyBean AiRequestLogRepository aiRequests;
    @MockitoSpyBean WorkspaceRepository workspaces;
    @Autowired ProposalService proposals;
    @Autowired AiBudget budget;
    @Autowired AiCircuitBreaker breaker;
    @Autowired DataSource dataSource;

    private final ExecutorService callers = Executors.newCachedThreadPool();

    @BeforeEach
    void provider() throws Exception {
        AdjustableClock.FIXED.set(null);
        breaker.get().reset();
        when(gateway.providerName()).thenReturn("test");
        when(gateway.modelName()).thenReturn("test-model");
        when(gateway.maxCostUsd(any())).thenReturn(HIGHEST);
        when(gateway.complete(any())).thenReturn(answer("0.30"));
    }

    @AfterEach
    void cleanUp() {
        callers.shutdownNow();
        AdjustableClock.FIXED.set(null);
        breaker.get().reset();
    }

    // ---- parallel calls ----

    @Test
    void ofTwoCallsForTheLastPartOfTheBudgetExactlyOneIsAccepted() throws Exception {
        spent("0.70");
        CountDownLatch refused = new CountDownLatch(1);
        whileTheProviderWaitsFor(refused);
        List<Future<ApiException>> calls = new ArrayList<>();

        try (Connection holder = lockWorkspaceOne()) {
            calls.add(callInBackground(refused));
            calls.add(callInBackground(refused));
            await("both calls to wait for the workspace row", () -> waitingForTheWorkspace() == 2);
            assertThat(countedToday()).isEqualByComparingTo("0.70");
            holder.commit();
        }

        assertThat(refusals(calls)).singleElement().satisfies(e -> assertThat(e).hasMessageContaining(STILL_RUNNING));
        verify(gateway, times(1)).complete(any());
        assertThat(countedToday()).isEqualByComparingTo(BUDGET);
    }

    @Test
    void ofTenCallsAtOnceOnlyTheThreeThatFitAreAccepted() throws Exception {
        CountDownLatch refused = new CountDownLatch(7);
        whileTheProviderWaitsFor(refused);
        List<Future<ApiException>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            calls.add(callInBackground(refused));
        }

        assertThat(refusals(calls)).hasSize(7);
        verify(gateway, times(3)).complete(any());
        assertThat(countedToday()).isEqualByComparingTo("0.90");
    }

    /**
     * The counter-test: the same calls without the workspace lock. Both read the sum before either one has written
     * its reservation, and the budget is exceeded. If this ever fails, the lock may no longer be what protects it.
     */
    @Test
    void withoutTheWorkspaceLockTheSameReservationWouldOverspend() throws Exception {
        spent("0.70");
        doReturn(Optional.of(workspaces.findById(1L).orElseThrow())).when(workspaces).lockById(1L);
        CyclicBarrier bothHaveReadTheSum = new CyclicBarrier(2);
        doAnswer(call -> {
            BigDecimal sum = countedToday(); // in the caller's transaction, like the real query
            bothHaveReadTheSum.await(30, TimeUnit.SECONDS);
            return sum;
        }).when(aiRequests).costSince(anyLong(), any());

        List<Future<ApiException>> calls = List.of(callInBackground(null), callInBackground(null));

        assertThat(refusals(calls)).isEmpty();
        assertThat(countedToday()).isEqualByComparingTo("1.30");
    }

    @Test
    void callsThatFitRunAtTheSameTimeAndHoldNoLockOrTransaction() throws Exception {
        AtomicReference<List<String>> whileRunning = new AtomicReference<>();
        AtomicReference<Long> locks = new AtomicReference<>();
        // Passes only when all three are inside the provider, and then looks at the database once.
        CyclicBarrier together = new CyclicBarrier(3, () -> {
            whileRunning.set(statuses());
            locks.set(jdbc.queryForObject("""
                    SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a USING (pid)
                    WHERE a.backend_type = 'client backend' AND l.pid <> pg_backend_pid()
                      AND l.relation IN ('workspaces'::regclass, 'ai_requests'::regclass)""", Long.class));
        });
        when(gateway.complete(any())).thenAnswer(call -> {
            together.await(30, TimeUnit.SECONDS);
            return answer("0.10");
        });

        List<Future<ApiException>> calls = List.of(callInBackground(null), callInBackground(null), callInBackground(null));

        assertThat(refusals(calls)).isEmpty();
        assertThat(whileRunning.get()).containsExactly("PENDING", "PENDING", "PENDING");
        assertThat(locks.get()).as("locks of open transactions on the two tables during the calls").isZero();
        assertThat(statuses()).containsExactly("SUCCESS", "SUCCESS", "SUCCESS");
        assertThat(countedToday()).isEqualByComparingTo("0.30");
    }

    @Test
    void anotherWorkspaceNeitherWaitsNorShares() throws Exception {
        spent("1.00");
        try (Connection holder = lockWorkspaceOne()) {
            assertThat(proposals.create(OUTSIDER, "x").aiCall().status()).isEqualTo("SUCCESS");
            holder.commit();
        }
    }

    // ---- what fits ----

    @Test
    void anExactFitIsAcceptedAndTheSmallestAmountMoreIsNot() {
        spent("0.70");
        proposals.create(ADMIN, "x");
        assertThat(countedToday()).isEqualByComparingTo(BUDGET);

        jdbc.update("DELETE FROM workflow_proposals");
        jdbc.update("DELETE FROM ai_requests");
        spent("0.700001");
        assertThat(refusal()).hasMessageContaining(USED_UP);
        assertThat(countedToday()).isEqualByComparingTo("0.700001");
    }

    @Test
    void aCallThatCostsNothingIsRefusedOnceTheBudgetIsUsedUp() {
        when(gateway.maxCostUsd(any())).thenReturn(BigDecimal.ZERO);
        spent("1.00");

        assertThat(refusal()).hasMessageContaining(USED_UP);
    }

    @Test
    void aCheapAnswerFreesTheRestOfItsReservation() throws Exception {
        spent("0.65");
        List<BigDecimal> whileRunning = new ArrayList<>();
        when(gateway.complete(any())).thenAnswer(call -> {
            whileRunning.add(countedToday());
            return answer("0.01");
        });

        proposals.create(ADMIN, "x");
        proposals.create(ADMIN, "x");

        assertThat(whileRunning).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("0.95"), new BigDecimal("0.96"));
        assertThat(countedToday()).isEqualByComparingTo("0.67");
    }

    // ---- refusals ----

    @Test
    void theRefusalSaysWhetherWaitingHelps() {
        AdjustableClock.FIXED.set(Instant.parse("2026-12-29T10:00:00Z"));
        spent("0.70");
        budget.reserve(ADMIN, PROMPT);

        assertThat(refusal()).hasMessageContaining(STILL_RUNNING)
                .satisfies(e -> assertThat(e.retryAfterSeconds()).isEqualTo(61));

        // Longer ago than the timeout: nobody waits for that call any more, so it keeps its price until midnight.
        AdjustableClock.FIXED.set(Instant.parse("2026-12-29T10:01:01Z"));
        assertThat(refusal()).hasMessageContaining(USED_UP)
                .satisfies(e -> assertThat(e.retryAfterSeconds()).isEqualTo(13 * 3600 + 58 * 60 + 59 + 1));
    }

    @Test
    void aRefusedCallLeavesNoTrace() throws Exception {
        spent("0.90");

        assertThat(refusal()).hasMessageContaining(USED_UP);

        verify(gateway, never()).complete(any());
        assertThat(statuses()).containsExactly("SUCCESS");
    }

    // ---- failures ----

    @ParameterizedTest
    @CsvSource({"TIMEOUT, 0.30", "REFUSED, 0.30", "PROVIDER_ERROR, 0", "RATE_LIMITED, 0", "NOT_CONFIGURED, 0"})
    void aFailedCallKeepsItsPriceOnlyIfItMayHaveBeenBilled(Category category, BigDecimal counted) throws Exception {
        when(gateway.complete(any())).thenThrow(new AiProviderException(category, "test"));

        ProposalDto proposal = proposals.create(ADMIN, "x");

        assertThat(proposal.errorCategory()).isEqualTo(category.name());
        assertThat(statuses()).containsExactly("ERROR");
        assertThat(countedToday()).isEqualByComparingTo(counted);
    }

    @Test
    void anAnswerThatCannotBeReadKeepsItsPrice() throws Exception {
        when(gateway.complete(any())).thenThrow(new IllegalStateException("unexpected answer"));

        assertThat(proposals.create(ADMIN, "x").errorCategory()).isEqualTo("PROVIDER_ERROR");

        assertThat(statuses()).containsExactly("ERROR");
        assertThat(countedToday()).isEqualByComparingTo(HIGHEST);
    }

    @Test
    void anOpenCircuitBreakerCostsNothing() throws Exception {
        breaker.get().transitionToOpenState();

        assertThat(proposals.create(ADMIN, "x").errorCategory()).isEqualTo("CIRCUIT_OPEN");

        verify(gateway, never()).complete(any());
        assertThat(statuses()).containsExactly("ERROR");
        assertThat(countedToday()).isEqualByComparingTo("0");
    }

    @Test
    void anInterruptedRequestStopsTheCallAndKeepsItsPrice() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        when(gateway.complete(any())).thenAnswer(call -> {
            inside.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                stopped.countDown();
            }
            return answer("0.01");
        });
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread request = new Thread(() -> {
            proposals.create(ADMIN, "x");
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        request.start();
        assertThat(inside.await(30, TimeUnit.SECONDS)).isTrue();

        request.interrupt();
        request.join(30_000);

        assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(stillInterrupted).isTrue();
        assertThat(statuses()).containsExactly("ERROR");
        assertThat(countedToday()).isEqualByComparingTo(HIGHEST);
    }

    /** The same state as after a crash during the call: the reservation is there and nobody settles it. */
    @Test
    void aReservationThatIsNeverSettledStaysCounted() {
        spent("0.50");
        doThrow(new DataAccessResourceFailureException("database down")).when(aiRequests).lockById(any());

        assertThatThrownBy(() -> proposals.create(ADMIN, "x")).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(statuses()).containsExactly("SUCCESS", "PENDING");
        assertThat(countedToday()).isEqualByComparingTo("0.80");
        assertThat(refusal()).isNotNull();
    }

    @Test
    void aReservationIsSettledOnlyOnce() {
        Long id = budget.reserve(ADMIN, PROMPT);
        budget.settle(id, answer("0.10"), null, new BigDecimal("0.10"), 5);

        assertThatThrownBy(() -> budget.settle(id, null, "TIMEOUT", HIGHEST, 9)).isInstanceOf(IllegalStateException.class);

        assertThat(statuses()).containsExactly("SUCCESS");
        assertThat(countedToday()).isEqualByComparingTo("0.10");
    }

    // ---- the UTC day ----

    @Test
    void aCallThatCrossesMidnightCountsForTheDayItWasReservedOn() throws Exception {
        AdjustableClock.FIXED.set(Instant.parse("2026-12-29T23:59:59Z"));
        spent("0.70");
        when(gateway.complete(any())).thenAnswer(call -> {
            AdjustableClock.FIXED.set(Instant.parse("2026-12-30T00:00:01Z"));
            return answer("0.20");
        });

        proposals.create(ADMIN, "x");

        assertThat(countedSince("2026-12-29T00:00:00Z")).isEqualByComparingTo("0.90");
        assertThat(countedSince("2026-12-30T00:00:00Z")).as("the new day starts with the full budget").isEqualByComparingTo("0");
        when(gateway.complete(any())).thenReturn(answer("0.30"));
        for (int i = 0; i < 3; i++) {
            proposals.create(ADMIN, "x");
        }
        assertThat(refusal()).hasMessageContaining(USED_UP);
    }

    @Test
    void theDayIsTakenAfterTheWaitForTheLock() throws Exception {
        AdjustableClock.FIXED.set(Instant.parse("2026-12-29T23:59:59Z"));
        spent("1.00");
        Future<ApiException> call;
        try (Connection holder = lockWorkspaceOne()) {
            call = callInBackground(null);
            await("the call to wait for the workspace row", () -> waitingForTheWorkspace() == 1);
            AdjustableClock.FIXED.set(Instant.parse("2026-12-30T00:00:01Z"));
            holder.commit();
        }

        assertThat(call.get(30, TimeUnit.SECONDS)).as("today's budget is untouched").isNull();
        assertThat(countedSince("2026-12-30T00:00:00Z")).isEqualByComparingTo("0.30");
    }

    // ---- helpers ----

    private static AiCompletion answer(String cost) {
        return new AiCompletion("{}", 10, 5, "test-model", new BigDecimal(cost));
    }

    private void spent(String cost) {
        jdbc.update("INSERT INTO ai_requests (workspace_id, requested_by, provider, model, prompt_version, latency_ms, "
                + "estimated_cost, status, created_at) VALUES (1, 1, 'test', 'earlier', 'v1', 1, ?, 'SUCCESS', ?::timestamptz)",
                new BigDecimal(cost), Optional.ofNullable(AdjustableClock.FIXED.get()).orElseGet(Instant::now).toString());
    }

    private BigDecimal countedToday() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(estimated_cost), 0) FROM ai_requests WHERE workspace_id = 1", BigDecimal.class);
    }

    private BigDecimal countedSince(String instant) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(estimated_cost), 0) FROM ai_requests WHERE workspace_id = 1 "
                + "AND created_at >= ?::timestamptz", BigDecimal.class, instant);
    }

    private List<String> statuses() {
        return jdbc.queryForList("SELECT status FROM ai_requests ORDER BY id", String.class);
    }

    private ApiException refusal() {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> proposals.create(ADMIN, "x"));
        assertThat(refused).as("the call is refused").isNotNull();
        return refused;
    }

    /** Accepted calls stay inside the provider until the others were refused, and check the limit while they are there. */
    private void whileTheProviderWaitsFor(CountDownLatch refused) throws Exception {
        when(gateway.complete(any())).thenAnswer(call -> {
            assertThat(refused.await(30, TimeUnit.SECONDS)).as("the other calls were refused").isTrue();
            assertThat(countedToday()).isLessThanOrEqualTo(BUDGET);
            return answer("0.30");
        });
    }

    private Future<ApiException> callInBackground(CountDownLatch refused) {
        return callers.submit(() -> {
            try {
                proposals.create(ADMIN, "x");
                return null;
            } catch (ApiException e) {
                if (refused != null) {
                    refused.countDown();
                }
                return e;
            }
        });
    }

    private static List<ApiException> refusals(List<Future<ApiException>> calls) throws Exception {
        List<ApiException> refused = new ArrayList<>();
        for (Future<ApiException> call : calls) {
            ApiException e = call.get(60, TimeUnit.SECONDS);
            if (e != null) {
                refused.add(e);
            }
        }
        return refused;
    }

    private Connection lockWorkspaceOne() throws Exception {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        connection.createStatement().execute("SELECT id FROM workspaces WHERE id = 1 FOR NO KEY UPDATE");
        return connection;
    }

    private long waitingForTheWorkspace() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock' AND query LIKE '%workspaces%'", Long.class);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waiting for " + what).isLessThan(deadline);
            Thread.sleep(10); // only between two looks at a state that will come, never instead of one
        }
    }
}
