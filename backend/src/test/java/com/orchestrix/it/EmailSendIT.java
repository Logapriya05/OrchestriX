package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.LeaseRecoveryJob;
import com.orchestrix.execution.engine.TaskClaimer;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.email.EmailSendTool;
import com.orchestrix.workflow.WorkflowService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The real email step against a local server that behaves like Resend, including its
 * deduplication by Idempotency-Key. "delivered" is what would have reached the inbox.
 */
class EmailSendIT extends IntegrationTestBase {

    /** How the fake provider treats the next request; NORMAL once the queue is empty. */
    enum Behaviour { NORMAL, SEND_BUT_DROP_ANSWER, SEND_BUT_ANSWER_500, RATE_LIMIT, REJECT }

    static final Queue<Behaviour> behaviours = new ArrayDeque<>();
    static final Map<String, String> idsByKey = new HashMap<>();
    static final Map<String, String> bodiesByKey = new HashMap<>();
    static final List<JsonNode> delivered = new ArrayList<>();
    static final List<String> keysSeen = new ArrayList<>();
    static final List<String> authorizations = new ArrayList<>();
    static final HttpServer PROVIDER = startProvider();

    @DynamicPropertySource
    static void emailSettings(DynamicPropertyRegistry registry) {
        registry.add("orchestrix.email.enabled", () -> true);
        registry.add("RESEND_API_KEY", () -> "test-key-not-real");
        registry.add("orchestrix.email.allowed-recipients", () -> "Owner@example.com, second@example.com");
        registry.add("orchestrix.email.base-url", () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort());
    }

    private static HttpServer startProvider() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/emails", EmailSendIT::handle); // one thread, so requests are handled in turn
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        keysSeen.add(key);
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        Behaviour behaviour = behaviours.isEmpty() ? Behaviour.NORMAL : behaviours.poll();
        if (behaviour == Behaviour.RATE_LIMIT) {
            answer(exchange, 429, "{\"name\":\"rate_limit_exceeded\"}");
            return;
        }
        if (behaviour == Behaviour.REJECT) {
            answer(exchange, 403, "{\"name\":\"validation_error\",\"message\":\"private provider detail\"}");
            return;
        }
        ObjectMapper json = new ObjectMapper();
        if (bodiesByKey.containsKey(key) && !json.readTree(bodiesByKey.get(key)).equals(json.readTree(body))) {
            answer(exchange, 409, "{\"name\":\"invalid_idempotent_request\"}");
            return;
        }
        if (!idsByKey.containsKey(key)) {
            delivered.add(json.readTree(body));
            bodiesByKey.put(key, body);
            idsByKey.put(key, "email-" + delivered.size());
        }
        switch (behaviour) {
            case SEND_BUT_DROP_ANSWER -> exchange.close();
            case SEND_BUT_ANSWER_500 -> answer(exchange, 500, "{\"name\":\"application_error\"}");
            default -> answer(exchange, 200, "{\"id\":\"" + idsByKey.get(key) + "\"}");
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.stop(0);
    }

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskClaimer claimer;
    @Autowired TaskWorker worker;
    @Autowired LeaseRecoveryJob recovery;
    @Autowired EmailSendTool tool;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void resetProvider() {
        behaviours.clear();
        idsByKey.clear();
        bodiesByKey.clear();
        delivered.clear();
        keysSeen.clear();
        authorizations.clear();
    }

    private static final String SEND = """
            [{"id":"text","type":"text.transform","params":{"operation":"UPPERCASE","text":"deploy done"}},
             {"id":"send","type":"email.send","params":{"to":"owner@example.com","subject":"Status","inputFrom":"text"},
              "dependsOn":["text"],"maxAttempts":3}]""";

    /** Starts a run and approves the email, so the next claim is the send. */
    private long approvedRun(String tasksJson) throws Exception {
        JsonNode definition = mapper.readTree("{\"schemaVersion\":1,\"tasks\":" + tasksJson + "}");
        long workflow = workflows.create(ADMIN, "email-" + System.nanoTime(), null, definition).id();
        workflows.publish(ADMIN, workflow, null);
        long run = executions.start(ADMIN, workflow, null).executionId();
        worker.drain(5);
        assertThat(delivered).as("nothing is sent before approval").isEmpty();
        approve(run);
        return run;
    }

    private void approve(long run) {
        var approvals = executions.get(ADMIN, run).approvals();
        executions.decide(MEMBER, approvals.get(approvals.size() - 1).id(), true, null);
    }

    private TaskDto send(long run) {
        return executions.get(ADMIN, run).tasks().stream().filter(t -> t.taskKey().equals("send")).findFirst().orElseThrow();
    }

    private String ledgerStatus() {
        return jdbc.queryForObject("SELECT status FROM email_deliveries", String.class);
    }

    @Test
    void sendsTheApprovedMessageOnce() throws Exception {
        long run = approvedRun(SEND);
        worker.drain(5);

        assertThat(executions.get(ADMIN, run).status()).isEqualTo("COMPLETED");
        assertThat(send(run).output().path("providerMessageId").asText()).isEqualTo("email-1");
        assertThat(delivered).singleElement().satisfies(email -> {
            assertThat(email.path("to").get(0).asText()).isEqualTo("owner@example.com");
            assertThat(email.path("subject").asText()).isEqualTo("Status");
            assertThat(email.path("text").asText()).isEqualTo("DEPLOY DONE");
        });
        assertThat(authorizations).containsExactly("Bearer test-key-not-real");
        // Who it went to and the provider's id are on record; the message and the key are not.
        String audit = jdbc.queryForObject("SELECT string_agg(metadata::text, ' ') FROM audit_events", String.class);
        assertThat(audit).contains("owner@example.com", "email-1").doesNotContain("DEPLOY DONE", "test-key-not-real");
        assertThat(jdbc.queryForObject("SELECT string_agg(payload::text, ' ') FROM outbox_events", String.class))
                .doesNotContain("owner@example.com", "test-key-not-real");
    }

    @Test
    void lostAnswersAreRetriedWithTheSameKeyAndDeliverOnce() throws Exception {
        behaviours.add(Behaviour.SEND_BUT_DROP_ANSWER);
        behaviours.add(Behaviour.SEND_BUT_ANSWER_500);
        long run = approvedRun(SEND);
        worker.drain(5);

        assertThat(send(run).status()).isEqualTo("SUCCEEDED");
        assertThat(send(run).attemptCount()).isEqualTo(3);
        assertThat(delivered).hasSize(1);
        assertThat(keysSeen).hasSizeGreaterThanOrEqualTo(3);
        assertThat(keysSeen.stream().distinct()).hasSize(1);
    }

    /** Runs the tool as a worker would, then "crashes": the engine never hears the result. */
    private void sendThenCrash() throws Exception {
        var claim = claimer.claimNext("worker-that-crashed", 60_000).orElseThrow();
        tool.execute(new ToolContext(claim.taskId(), claim.executionId() + ":send", claim.attempt(), claim.params(),
                claim.upstreamOutputs(), Map.of("api-key", "test-key-not-real")));
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second' WHERE id = ?", claim.taskId());
        assertThat(recovery.recoverExpired()).isEqualTo(1);
    }

    @Test
    void crashAfterTheSendWasRecordedDoesNotEvenCallTheProviderAgain() throws Exception {
        long run = approvedRun(SEND);
        sendThenCrash();
        worker.drain(5);

        assertThat(send(run).status()).isEqualTo("SUCCEEDED");
        assertThat(send(run).output().path("alreadySent").asBoolean()).isTrue();
        assertThat(delivered).hasSize(1);
        assertThat(keysSeen).hasSize(1);
    }

    @Test
    void crashBetweenTheSendAndRecordingItDeliversOnce() throws Exception {
        long run = approvedRun(SEND);
        sendThenCrash();
        jdbc.update("UPDATE email_deliveries SET status = 'IN_FLIGHT', sent_at = NULL, provider_message_id = NULL");
        worker.drain(5);

        assertThat(send(run).status()).isEqualTo("SUCCEEDED");
        assertThat(keysSeen).hasSize(2);
        assertThat(delivered).hasSize(1);
    }

    @Test
    void anUnclearSendIsNotRepeatedOnceTheProviderHasForgottenTheKey() throws Exception {
        long run = approvedRun(SEND);
        sendThenCrash();
        jdbc.update("UPDATE email_deliveries SET status = 'IN_FLIGHT', sent_at = NULL, first_attempt_at = now() - interval '23 hours 1 minute'");
        idsByKey.clear(); // the provider would now send it again
        bodiesByKey.clear();
        worker.drain(5);

        assertThat(send(run).status()).isEqualTo("FAILED");
        assertThat(send(run).errorCategory()).isEqualTo("DELIVERY_UNKNOWN");
        assertThat(delivered).hasSize(1);

        executions.retry(ADMIN, run); // an operator retry must not get around it
        approve(run);
        worker.drain(5);
        assertThat(send(run).errorCategory()).isEqualTo("DELIVERY_UNKNOWN");
        assertThat(delivered).hasSize(1);
    }

    @Test
    void aRefusedEmailCanBeSentLaterByAnOperatorRetry() throws Exception {
        behaviours.add(Behaviour.RATE_LIMIT);
        behaviours.add(Behaviour.REJECT);
        long run = approvedRun(SEND);
        worker.drain(5);

        assertThat(send(run).status()).isEqualTo("FAILED");
        assertThat(send(run).attemptCount()).isEqualTo(2); // rate limit retried, rejection not
        assertThat(send(run).errorCategory()).isEqualTo("PROVIDER_REJECTED");
        assertThat(send(run).errorMessage()).doesNotContain("private provider detail");
        assertThat(ledgerStatus()).isEqualTo("NOT_SENT");

        // Nothing was sent, so even days later it is safe to try again, with a new key.
        jdbc.update("UPDATE email_deliveries SET first_attempt_at = now() - interval '3 days'");
        executions.retry(ADMIN, run);
        approve(run);
        worker.drain(5);
        assertThat(send(run).status()).isEqualTo("SUCCEEDED");
        assertThat(delivered).hasSize(1);
        assertThat(keysSeen).doesNotHaveDuplicates();
    }

    @Test
    void aRefusalAfterAnUnclearTryDoesNotCountAsNotSent() throws Exception {
        behaviours.add(Behaviour.SEND_BUT_ANSWER_500);
        behaviours.add(Behaviour.REJECT);
        long run = approvedRun(SEND);
        worker.drain(5);

        assertThat(send(run).status()).isEqualTo("FAILED");
        assertThat(ledgerStatus()).isEqualTo("IN_FLIGHT");
        executions.retry(ADMIN, run);
        approve(run);
        worker.drain(5);
        assertThat(send(run).status()).isEqualTo("SUCCEEDED");
        assertThat(delivered).hasSize(1);
    }

    @Test
    void onlyListedRecipientsAndSingleLineSubjectsAreAccepted() {
        assertThatThrownBy(() -> approvedRun(SEND.replace("owner@example.com", "stranger@example.com")))
                .isInstanceOf(ApiException.class);
        assertThat(tool.validateParams(Map.of("to", "stranger@example.com", "subject", "Hi", "message", "x")))
                .singleElement().asString().contains("allowed recipients").doesNotContain("owner@example.com");
        assertThat(tool.validateParams(Map.of("to", "owner@example.com", "subject", "Hi\nBcc: x", "message", "x"))).hasSize(1);
        assertThat(tool.validateParams(Map.of("to", "OWNER@example.com", "subject", "Hi", "message", "x"))).isEmpty();
    }
}
