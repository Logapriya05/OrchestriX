package com.orchestrix.tool;

import java.util.Map;

/** One field of a tool's result: its type, whether it must be there, and a description for people. */
public record ToolOutput(Type type, boolean required, String description) {

    public enum Type {
        TEXT, NUMBER, BOOLEAN,
        /** For a value passed on from an earlier task, which may be either. */
        TEXT_OR_NUMBER;

        boolean accepts(Object value) {
            return switch (this) {
                case TEXT -> value instanceof String;
                case NUMBER -> value instanceof Number;
                case BOOLEAN -> value instanceof Boolean;
                case TEXT_OR_NUMBER -> value instanceof String || value instanceof Number;
            };
        }
    }

    public static ToolOutput required(Type type, String description) {
        return new ToolOutput(type, true, description);
    }

    public static ToolOutput optional(Type type, String description) {
        return new ToolOutput(type, false, description);
    }

    /** The usual case: one required "result" of this type. */
    public static Map<String, ToolOutput> result(Type type, String description) {
        return Map.of("result", required(type, description));
    }
}
