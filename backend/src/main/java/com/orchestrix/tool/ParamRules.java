package com.orchestrix.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Small helpers that keep each handler's parameter validation short and consistent. */
public final class ParamRules {

    private final Map<String, Object> params;
    private final List<String> errors = new ArrayList<>();

    private ParamRules(Map<String, Object> params) {
        this.params = params == null ? Map.of() : params;
    }

    public static ParamRules of(Map<String, Object> params) {
        return new ParamRules(params);
    }

    public ParamRules onlyKeys(Set<String> allowed) {
        for (String key : params.keySet()) {
            if (!allowed.contains(key)) {
                errors.add("unknown parameter '" + key + "'");
            }
        }
        return this;
    }

    public ParamRules requiredEnum(String key, Set<String> values) {
        Object value = params.get(key);
        if (!(value instanceof String s) || !values.contains(s)) {
            errors.add("'" + key + "' must be one of " + values);
        }
        return this;
    }

    public ParamRules optionalString(String key, int maxLength) {
        Object value = params.get(key);
        if (value != null && (!(value instanceof String s) || s.length() > maxLength)) {
            errors.add("'" + key + "' must be text of at most " + maxLength + " characters");
        }
        return this;
    }

    public ParamRules optionalPattern(String key, String regex, String description) {
        Object value = params.get(key);
        if (value != null && (!(value instanceof String s) || !s.matches(regex))) {
            errors.add("'" + key + "' must be " + description);
        }
        return this;
    }

    /** Either the literal key or an inputFrom reference must be present. */
    public ParamRules requiredUnlessInputFrom(String key) {
        if (!params.containsKey(key) && !params.containsKey(ToolContext.INPUT_FROM)) {
            errors.add("'" + key + "' or 'inputFrom' is required");
        }
        return this;
    }

    public ParamRules check(boolean condition, String error) {
        if (!condition) {
            errors.add(error);
        }
        return this;
    }

    public List<String> errors() {
        return List.copyOf(errors);
    }
}
