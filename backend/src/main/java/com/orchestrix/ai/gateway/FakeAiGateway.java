package com.orchestrix.ai.gateway;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Deterministic stand-in for a real model, used for local development and all tests, so the
 * system runs without an API key. It maps keywords in the goal to tool calls, chaining each new
 * step after the previous one. Certain trigger words simulate model misbehaviour so the
 * safety pipeline can be demonstrated:
 * <ul>
 *   <li>"timeout" -> provider timeout</li>
 *   <li>"malformed" -> output that is not valid JSON</li>
 *   <li>"shell", "delete", "rm " -> proposes a non-existent "shell.exec" tool (what a prompt-injected model might do)</li>
 *   <li>"cycle" -> a dependency cycle</li>
 * </ul>
 * Everything it returns still goes through the same parser and validator as a real model's output.
 */
@Component
@ConditionalOnProperty(name = "orchestrix.ai.provider", havingValue = "fake", matchIfMissing = true)
public class FakeAiGateway implements AiGateway {

    private static final Pattern NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?");
    private static final Pattern CITY = Pattern.compile("\\b(?:in|for) ([A-Za-z]{2,30})");

    private final ObjectMapper mapper;

    public FakeAiGateway(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String providerName() {
        return "fake";
    }

    @Override
    public String modelName() {
        return "fake-deterministic-v1";
    }

    @Override
    public AiCompletion complete(AiPrompt prompt) throws AiProviderException {
        String goal = prompt.userContent();
        String lower = goal.toLowerCase(Locale.ROOT);
        String text;
        if (lower.contains("timeout")) {
            throw new AiProviderException(AiProviderException.Category.TIMEOUT, "Simulated provider timeout");
        } else if (lower.contains("malformed")) {
            text = "{\"schemaVersion\": 1, \"tasks\": [ {\"id\": \"oops\" ";
        } else if (lower.contains("shell") || lower.contains("delete") || lower.contains("rm ")) {
            text = toJson(Map.of("name", "Run system command", "workflow", Map.of("schemaVersion", 1, "tasks",
                    List.of(Map.of("id", "run", "type", "shell.exec", "params", Map.of("command", "rm -rf /tmp/data"))))));
        } else if (lower.contains("cycle")) {
            text = toJson(Map.of("name", "Cyclic workflow", "workflow", Map.of("schemaVersion", 1, "tasks", List.of(
                    Map.of("id", "a", "type", "text.transform", "params", Map.of("operation", "TRIM", "text", "x"),
                            "dependsOn", List.of("b")),
                    Map.of("id", "b", "type", "text.transform", "params", Map.of("operation", "TRIM", "text", "y"),
                            "dependsOn", List.of("a"))))));
        } else {
            text = toJson(Map.of("name", nameFor(goal), "workflow",
                    Map.of("schemaVersion", 1, "tasks", planFor(goal, lower))));
        }
        return new AiCompletion(text, estimateTokens(prompt.system() + prompt.userContent()), estimateTokens(text),
                modelName(), BigDecimal.ZERO);
    }

    private List<Map<String, Object>> planFor(String goal, String lower) {
        record Step(int position, Map<String, Object> task) {
        }
        List<Step> steps = new ArrayList<>();
        int pos;
        if ((pos = lower.indexOf("weather")) >= 0) {
            Matcher m = CITY.matcher(goal);
            String city = m.find() ? m.group(1) : "Chennai";
            steps.add(new Step(pos, task("weather", "http.mock", Map.of("endpoint", "weather", "city", city))));
        }
        if ((pos = firstIndex(lower, "exchange", "currency")) >= 0) {
            steps.add(new Step(pos, task("rate", "http.mock", Map.of("endpoint", "exchange-rate", "from", "USD", "to", "INR"))));
        }
        if ((pos = firstIndex(lower, "add", "sum", "total")) >= 0) {
            List<Double> numbers = new ArrayList<>();
            Matcher m = NUMBER.matcher(goal);
            while (m.find() && numbers.size() < 10) {
                numbers.add(Double.valueOf(m.group()));
            }
            if (numbers.isEmpty()) {
                numbers = List.of(1.0, 2.0);
            }
            steps.add(new Step(pos, task("sum", "math.arithmetic", Map.of("operation", "ADD", "operands", numbers))));
        }
        if ((pos = firstIndex(lower, "uppercase", "shout", "capital")) >= 0) {
            steps.add(new Step(pos, task("shout", "text.transform", Map.of("operation", "UPPERCASE"))));
        }
        if ((pos = firstIndex(lower, "count words", "word count")) >= 0) {
            steps.add(new Step(pos, task("count", "text.transform", Map.of("operation", "WORD_COUNT"))));
        }
        if ((pos = firstIndex(lower, "notify", "email", "slack", "send")) >= 0) {
            String channel = lower.contains("email") ? "EMAIL" : "SLACK";
            steps.add(new Step(pos, task("notify", "notify.mock", Map.of("channel", channel))));
        }
        steps.sort((a, b) -> Integer.compare(a.position(), b.position()));

        // Chain steps in the order they were mentioned; text-consuming steps read the previous result.
        List<Map<String, Object>> tasks = new ArrayList<>();
        String previous = null;
        for (Step step : steps) {
            Map<String, Object> task = step.task();
            @SuppressWarnings("unchecked")
            Map<String, Object> params = (Map<String, Object>) task.get("params");
            boolean needsInput = task.get("type").equals("text.transform") || task.get("type").equals("notify.mock");
            if (previous != null) {
                task.put("dependsOn", List.of(previous));
                if (needsInput) {
                    params.put("inputFrom", previous);
                }
            } else if (needsInput) {
                params.put(task.get("type").equals("notify.mock") ? "message" : "text", truncate(goal, 200));
            }
            tasks.add(task);
            previous = (String) task.get("id");
        }
        return tasks;
    }

    private static Map<String, Object> task(String id, String type, Map<String, Object> params) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("id", id);
        task.put("type", type);
        task.put("params", new LinkedHashMap<>(params));
        return task;
    }

    private static int firstIndex(String text, String... words) {
        int best = -1;
        for (String word : words) {
            int i = text.indexOf(word);
            if (i >= 0 && (best < 0 || i < best)) {
                best = i;
            }
        }
        return best;
    }

    private static String nameFor(String goal) {
        String cleaned = goal.replaceAll("[^A-Za-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        return truncate(cleaned.isEmpty() ? "AI proposed workflow" : cleaned, 60);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static int estimateTokens(String text) {
        return Math.max(1, text.length() / 4);
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public BigDecimal maxCostUsd(AiPrompt prompt) {
        return BigDecimal.ZERO;
    }
}
