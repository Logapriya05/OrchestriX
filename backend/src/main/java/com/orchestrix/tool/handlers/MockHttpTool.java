package com.orchestrix.tool.handlers;

import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ParamRules;
import com.orchestrix.tool.ToolAudit;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolException;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolOutput;
import com.orchestrix.tool.ToolOutput.Type;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Stands in for an external HTTP integration without any network access. The caller picks one of
 * a fixed set of named endpoints, never a URL, so this tool cannot be used to fetch arbitrary
 * addresses (SSRF). Responses are deterministic. "flaky" fails twice then succeeds, and
 * "unavailable" always fails, so retry and failure paths can be demonstrated and tested.
 */
@Component
public class MockHttpTool implements ToolHandler {

    static final Set<String> ENDPOINTS = Set.of("weather", "exchange-rate", "flaky", "unavailable");
    private static final Map<String, String> RATES_TO_USD = Map.of(
            "USD", "1", "INR", "0.012", "EUR", "1.08", "GBP", "1.27", "JPY", "0.0067");

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "http.mock", 1, "Call a simulated external API by endpoint name (no real network access).",
            WorkspaceRole.MEMBER, false, Duration.ofSeconds(3), true, 0,
            Map.of("result", ToolOutput.required(Type.TEXT, "The endpoint's answer"),
                    "temperatureC", ToolOutput.optional(Type.NUMBER, "For weather: degrees Celsius")),
            TextTransformTool.orderedMap("endpoint", "One of weather, exchange-rate, flaky, unavailable",
                    "city", "For weather: city name (letters and spaces, max 50)",
                    "from", "For exchange-rate: currency code (USD, INR, EUR, GBP, JPY)",
                    "to", "For exchange-rate: currency code (USD, INR, EUR, GBP, JPY)"),
            Map.of(), ToolAudit.ofParams("endpoint"));

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public List<String> validateParams(Map<String, Object> params) {
        ParamRules rules = ParamRules.of(params)
                .onlyKeys(Set.of("endpoint", "city", "from", "to"))
                .requiredEnum("endpoint", ENDPOINTS)
                .optionalPattern("city", "[A-Za-z ]{1,50}", "letters and spaces, max 50 characters");
        Object endpoint = params == null ? null : params.get("endpoint");
        if ("exchange-rate".equals(endpoint)) {
            rules.requiredEnum("from", RATES_TO_USD.keySet()).requiredEnum("to", RATES_TO_USD.keySet());
        }
        return rules.errors();
    }

    @Override
    public Map<String, Object> execute(ToolContext context) throws ToolException {
        String endpoint = (String) context.params().get("endpoint");
        return switch (endpoint) {
            case "weather" -> {
                String city = (String) context.params().getOrDefault("city", "Chennai");
                int temperature = 18 + Math.floorMod(city.toLowerCase().hashCode(), 17);
                yield Map.of("result", city + ": " + temperature + "C, clear", "temperatureC", temperature);
            }
            case "exchange-rate" -> {
                java.math.BigDecimal from = new java.math.BigDecimal(RATES_TO_USD.get((String) context.params().get("from")));
                java.math.BigDecimal to = new java.math.BigDecimal(RATES_TO_USD.get((String) context.params().get("to")));
                yield Map.of("result", from.divide(to, java.math.MathContext.DECIMAL64).stripTrailingZeros().toPlainString());
            }
            case "flaky" -> {
                if (context.attempt() < 3) {
                    throw ToolException.retryable("PROVIDER_UNAVAILABLE", "Simulated transient failure on attempt " + context.attempt());
                }
                yield Map.of("result", "ok after " + context.attempt() + " attempts");
            }
            case "unavailable" -> throw ToolException.retryable("PROVIDER_UNAVAILABLE", "Simulated provider outage");
            default -> throw ToolException.permanent("INVALID_INPUT", "Unknown endpoint");
        };
    }
}
