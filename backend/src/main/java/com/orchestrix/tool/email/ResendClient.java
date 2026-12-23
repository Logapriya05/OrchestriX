package com.orchestrix.tool.email;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Calls Resend's "send email" endpoint and sorts the answer into what it proves about delivery.
 * The address comes from server settings, never from a workflow, and redirects are not followed.
 */
@Component
@EmailEnabled
public class ResendClient {

    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper mapper;
    private final EmailProperties settings;
    private final URI endpoint;

    public ResendClient(EmailProperties settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
        this.endpoint = settings.baseUrl().resolve("/emails");
    }

    public sealed interface Result {

        record Sent(String messageId) implements Result {
        }

        /** The provider rejected this request, so this request did not send anything. */
        record Refused(int httpStatus, String errorName, boolean retryable) implements Result {
        }

        /** No usable answer: the email may or may not have been sent. */
        record Unclear(String reason) implements Result {
        }

        /** The key was already used with different content, so an earlier request got through. */
        record KeyConflict() implements Result {
        }
    }

    public Result send(String apiKey, UUID idempotencyKey, String to, String subject, String text) throws InterruptedException {
        try {
            byte[] body = mapper.writeValueAsBytes(
                    Map.of("from", settings.from(), "to", List.of(to), "subject", subject, "text", text));
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "orchestrix")
                    .header("Idempotency-Key", idempotencyKey.toString())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                return classify(response.statusCode(), parse(in.readNBytes(MAX_RESPONSE_BYTES)));
            }
        } catch (IOException e) {
            return new Result.Unclear("no answer (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static Result classify(int status, JsonNode body) {
        if (status >= 200 && status < 300) {
            return new Result.Sent(body.path("id").asText(null));
        }
        String error = body.path("name").asText("unknown_error");
        if (status == 409) {
            return error.equals("invalid_idempotent_request") ? new Result.KeyConflict()
                    : new Result.Unclear("another request with the same key is in progress");
        }
        if (status == 429) {
            return new Result.Refused(status, error, error.equals("rate_limit_exceeded"));
        }
        if (status >= 400 && status < 500 && status != 408) {
            return new Result.Refused(status, error, false);
        }
        return new Result.Unclear("HTTP " + status);
    }

    private JsonNode parse(byte[] body) {
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            return mapper.createObjectNode(); // the status code alone decides
        }
    }
}
