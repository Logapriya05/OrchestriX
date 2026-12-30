package com.orchestrix.ai.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.orchestrix.ai.proposal.AiCircuitBreaker;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.it.IntegrationTestBase;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * With an API key, one AI call is one request: the SDK does not retry (ADR-048) and the HTTP client below it does not repeat (ADR-049).
 * A request whose connection is lost may have been billed, and a second try that fails differently would hide that:
 * the call would then count as free. This uses the gateway as the application builds it, with the real SDK, against
 * a local server that counts complete requests.
 */
@Timeout(60)
@TestPropertySource(properties = "orchestrix.ai.provider=anthropic")
class AnthropicNoRetryIT extends IntegrationTestBase {

    private static final String GOAL = "add 2 and 3";
    private static final String RESET = "reset";
    /** Closes the connection, so that a test that runs later cannot reuse it by accident. */
    private static final String RATE_LIMITED = response("429 Too Many Requests\r\nconnection: close",
            "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}");
    private static final String ANSWER = response("200 OK", """
            {"id":"msg_test","type":"message","role":"assistant","model":"claude-opus-5-5","stop_reason":"end_turn",
             "stop_sequence":null,"content":[{"type":"text","text":"{}"}],"usage":{"input_tokens":1000,"output_tokens":100}}""");

    /** Says nothing about closing, then closes: what happens to a connection that was idle for too long. */
    private static final String ANSWER_THEN_CLOSE = ANSWER + " ";

    /** What the server does with each request, in order. A request that nobody planned is answered with 429. */
    private static final LinkedBlockingQueue<String> PLAN = new LinkedBlockingQueue<>();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final List<Integer> CONNECTIONS = new CopyOnWriteArrayList<>();
    private static ServerSocket server;

    @Autowired AnthropicAiGateway gateway;
    @Autowired PromptTemplates prompts;
    @Autowired ProposalService proposals;
    @Autowired AiCircuitBreaker breaker;

    /** The SDK reads these system properties like its environment variables. They must be there before the context starts. */
    @DynamicPropertySource
    static void startServer(DynamicPropertyRegistry registry) throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        System.setProperty("anthropic.baseUrl", "http://127.0.0.1:" + server.getLocalPort());
        System.setProperty("anthropic.apiKey", "test-key-not-real");
        Thread.ofPlatform().daemon().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket connection = server.accept();
                    Thread.ofPlatform().daemon().start(() -> serve(connection));
                } catch (IOException e) {
                    return; // closed at the end of the test
                }
            }
        });
    }

    @AfterAll
    static void stopServer() throws IOException {
        System.clearProperty("anthropic.baseUrl");
        System.clearProperty("anthropic.apiKey");
        server.close();
    }

    @BeforeEach
    void forgetEarlierRequests() {
        PLAN.clear();
        REQUESTS.clear();
        CONNECTIONS.clear();
        breaker.get().reset(); // several tests in a row end with an error
    }

    @Test
    void aLostConnectionIsNotTriedAgainAndKeepsTheHighestPrice() {
        PLAN.add(RESET);

        ProposalDto proposal = proposals.create(ADMIN, GOAL);

        assertThat(REQUESTS).as("complete HTTP requests").singleElement().satisfies(body -> assertThat(body).contains(GOAL));
        assertSettled(proposal, "TIMEOUT", highestPrice());
    }

    /**
     * A server may close a connection that it kept open. Before ADR-051 the next call used that connection, failed
     * within milliseconds and counted as billed, although the provider had never seen it.
     */
    @Test
    void aConnectionThatTheServerClosedAfterAnAnswerDoesNotFailTheNextCall() throws InterruptedException {
        PLAN.addAll(List.of(ANSWER_THEN_CLOSE, ANSWER));
        assertThat(proposals.create(ADMIN, GOAL).aiCall().status()).isEqualTo("SUCCESS");
        Thread.sleep(200); // the end of the connection has arrived

        assertThat(proposals.create(ADMIN, GOAL).aiCall().status()).isEqualTo("SUCCESS");
        assertThat(REQUESTS).as("complete HTTP requests of both calls").hasSize(2);
    }

    /** The HTTP client below the SDK would treat a connection that worked before differently from a new one. */
    @Test
    void aLostConnectionAfterACallThatWorkedIsNotTriedAgainEither() {
        PLAN.addAll(List.of(ANSWER, RESET));
        assertThat(proposals.create(ADMIN, GOAL).aiCall().status()).isEqualTo("SUCCESS");
        jdbc.update("DELETE FROM workflow_proposals");
        jdbc.update("DELETE FROM ai_requests");

        ProposalDto proposal = proposals.create(ADMIN, GOAL);

        assertThat(CONNECTIONS).as("each call opens its own connection (ADR-051)").hasSize(2);
        assertThat(REQUESTS).as("complete HTTP requests of both calls").hasSize(2);
        assertSettled(proposal, "TIMEOUT", highestPrice());
    }

    @Test
    void anErrorFromTheProviderIsNotTriedAgainAndCostsNothing() {
        PLAN.addAll(List.of(RATE_LIMITED, ANSWER));

        ProposalDto proposal = proposals.create(ADMIN, GOAL);

        assertThat(REQUESTS).as("complete HTTP requests").hasSize(1);
        assertSettled(proposal, "RATE_LIMITED", BigDecimal.ZERO);
    }

    /** Without ADR-049, the HTTP client sends the POST again after the first three, and a GET after the last. ANSWER would wait for it. */
    @ParameterizedTest
    @ValueSource(strings = {"307 Temporary Redirect\r\nlocation: /v1/messages", "308 Permanent Redirect\r\nlocation: /v1/messages",
            "503 Service Unavailable\r\nretry-after: 0", "302 Found\r\nlocation: /v1/messages"})
    void anAnswerThatInvitesASecondRequestIsNotFollowed(String status) {
        PLAN.addAll(List.of(response(status + "\r\nconnection: close", "{}"), ANSWER));

        ProposalDto proposal = proposals.create(ADMIN, GOAL);

        assertThat(REQUESTS).as("complete HTTP requests").hasSize(1);
        assertSettled(proposal, "PROVIDER_ERROR", BigDecimal.ZERO);
    }

    private BigDecimal highestPrice() {
        BigDecimal highest = gateway.maxCostUsd(prompts.workflowProposal(GOAL));
        assertThat(highest).isPositive();
        return highest;
    }

    private void assertSettled(ProposalDto proposal, String errorCategory, BigDecimal cost) {
        assertThat(proposal.errorCategory()).isEqualTo(errorCategory);
        var row = jdbc.queryForMap("SELECT status, error_category, estimated_cost FROM ai_requests");
        assertThat(row).containsEntry("status", "ERROR").containsEntry("error_category", errorCategory);
        assertThat((BigDecimal) row.get("estimated_cost")).isEqualByComparingTo(cost);
    }

    private static void serve(Socket connection) {
        CONNECTIONS.add(connection.getPort());
        try (connection) {
            for (String body = readRequest(connection.getInputStream()); body != null; body = readRequest(connection.getInputStream())) {
                REQUESTS.add(body);
                String next = PLAN.poll();
                if (RESET.equals(next)) {
                    connection.setSoLinger(true, 0); // close with a reset instead of a normal end
                    return;
                }
                connection.getOutputStream().write((next == null ? RATE_LIMITED : next.strip()).getBytes(StandardCharsets.UTF_8));
                connection.getOutputStream().flush();
                if (ANSWER_THEN_CLOSE.equals(next)) {
                    return;
                }
            }
        } catch (IOException e) {
            // the client has gone
        }
    }

    /** @return the body of the next request once all of it has arrived, or null if the client closed the connection */
    private static String readRequest(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            int next = in.read();
            if (next < 0) {
                return null;
            }
            head.append((char) next);
        }
        int length = head.toString().lines().filter(line -> line.toLowerCase().startsWith("content-length:"))
                .mapToInt(line -> Integer.parseInt(line.substring(15).strip())).findFirst().orElse(0); // a GET has no body
        byte[] body = in.readNBytes(length);
        return body.length < length ? null : new String(body, StandardCharsets.UTF_8);
    }

    private static String response(String status, String body) {
        return "HTTP/1.1 " + status + "\r\ncontent-type: application/json\r\ncontent-length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
    }
}
