package com.orchestrix.ai.gateway;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.NoCredentialsException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.orchestrix.common.config.OrchestrixProperties;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Real-model adapter using the official Anthropic Java SDK. Selected with
 * ORCHESTRIX_AI_PROVIDER=anthropic; everything else in the system only sees {@link AiGateway}.
 *
 * <ul>
 *   <li>Credentials come from the environment (ANTHROPIC_API_KEY or an `ant auth login` profile);
 *       nothing secret is stored in config or logged.</li>
 *   <li>The goal is sent as delimited data inside &lt;goal&gt; tags, never merged into the system text.</li>
 *   <li>HTTP timeout = the configured AI timeout, one HTTP request per call (two after a 401 with a profile, ADR-048); ProposalService enforces the overall deadline.</li>
 *   <li>Server-side fallbacks are on by default, so a refusal by the primary model can be answered by
 *       another model; the model that answered is recorded.</li>
 *   <li>The reply is still untrusted text: ProposalService parses and validates it like any other input.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "orchestrix.ai.provider", havingValue = "anthropic")
public class AnthropicAiGateway implements AiGateway {

    private static final Logger log = LoggerFactory.getLogger(AnthropicAiGateway.class);
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    /** The API does not document redirects for this call. Without this, a 302 would be followed as a GET. */
    private static final RequestOptions NO_REDIRECTS = RequestOptions.builder().followRedirects(false).build();

    private final AnthropicClient client;
    private final OrchestrixProperties.Ai.Anthropic settings;

    @Autowired
    public AnthropicAiGateway(OrchestrixProperties properties) {
        this(AnthropicOkHttpClient.builder()
                .fromEnv()
                .timeout(Duration.ofMillis(properties.ai().timeoutMs()))
                .maxRetries(0) // a second try could hide that the first one was billed (ADR-048)
                // Every call opens its own connection. A kept one may have been closed by the server meanwhile, and a request
                // that may not be repeated then fails without having been sent (ADR-051).
                .maxIdleConnections(0).keepAliveDuration(Duration.ofSeconds(1))
                .addInterceptor(SendOnceBody.INTERCEPTOR) // the HTTP client must not repeat it either (ADR-049)
                .build(), properties.ai().anthropic());
    }

    /** For tests: lets a client point at a local mock server. */
    AnthropicAiGateway(AnthropicClient client, OrchestrixProperties.Ai.Anthropic settings) {
        this.client = client;
        this.settings = settings;
    }

    @Override
    public String providerName() {
        return "anthropic";
    }

    @Override
    public String modelName() {
        return settings.model();
    }

    @Override
    public AiCompletion complete(AiPrompt prompt) throws AiProviderException {
        MessageCreateParams.Builder request = MessageCreateParams.builder()
                .model(settings.model())
                .maxTokens(settings.maxOutputTokens())
                .system(prompt.system())
                .addUserMessage("<goal>\n" + withoutGoalTags(prompt.userContent()) + "\n</goal>")
                .outputConfig(BetaOutputConfig.builder()
                        .effort(BetaOutputConfig.Effort.of(settings.effort().toLowerCase(Locale.ROOT)))
                        .build());
        if (settings.fallbacks()) {
            request.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault();
        }
        BetaMessage response;
        try {
            response = client.beta().messages().create(request.build(), NO_REDIRECTS);
        } catch (RateLimitException e) {
            throw new AiProviderException(AiProviderException.Category.RATE_LIMITED, "Provider rate limit reached");
        } catch (NoCredentialsException | UnauthorizedException | PermissionDeniedException e) {
            throw new AiProviderException(AiProviderException.Category.NOT_CONFIGURED, "Anthropic credentials missing or not accepted");
        } catch (AnthropicServiceException e) {
            log.warn("Anthropic API error: status={} type={}", e.statusCode(), e.type().map(Object::toString).orElse("?"));
            throw new AiProviderException(AiProviderException.Category.PROVIDER_ERROR, "Provider returned HTTP " + e.statusCode());
        } catch (AnthropicIoException e) {
            throw new AiProviderException(AiProviderException.Category.TIMEOUT, "Provider unreachable or timed out");
        }

        Optional<BetaStopReason> stop = response.stopReason();
        if (stop.isPresent() && stop.get().equals(BetaStopReason.REFUSAL)) {
            throw new AiProviderException(AiProviderException.Category.REFUSED, "Model declined the request");
        }
        String text = response.content().stream()
                .flatMap(block -> block.text().stream())
                .map(t -> t.text())
                .collect(Collectors.joining());
        int in = Math.toIntExact(response.usage().inputTokens());
        int out = Math.toIntExact(response.usage().outputTokens());
        return new AiCompletion(stripCodeFence(text), in, out, response.model().asString(), cost(in, out));
    }

    /** A token is at least one byte of text, so the byte count is a safe upper limit for the input. */
    @Override
    public BigDecimal maxCostUsd(AiPrompt prompt) {
        long inputBytes = (prompt.system() + prompt.userContent()).getBytes(StandardCharsets.UTF_8).length;
        return cost(inputBytes, settings.maxOutputTokens());
    }

    BigDecimal cost(long inputTokens, long outputTokens) {
        return settings.inputUsdPerMtok().multiply(BigDecimal.valueOf(inputTokens))
                .add(settings.outputUsdPerMtok().multiply(BigDecimal.valueOf(outputTokens)))
                .divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    /** A goal that contains "</goal>" could otherwise end the data section and continue as instructions. */
    private static String withoutGoalTags(String goal) {
        return goal.replaceAll("(?i)<\\s*/?\\s*goal\\b[^>]*>", "[goal]");
    }

    /** Models sometimes wrap JSON in a Markdown fence; remove it so the strict parser sees plain JSON. */
    static String stripCodeFence(String text) {
        String t = text.strip();
        if (t.startsWith("```")) {
            int firstNewline = t.indexOf('\n');
            int lastFence = t.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return t.substring(firstNewline + 1, lastFence).strip();
            }
        }
        return t;
    }

    @PreDestroy
    void close() {
        client.close();
    }
}
