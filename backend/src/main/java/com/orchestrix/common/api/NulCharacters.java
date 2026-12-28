package com.orchestrix.common.api;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Optional;

/**
 * Finds the NUL character (U+0000) in JSON. JSON may carry it as an escape, but PostgreSQL refuses it in
 * text and jsonb columns, so it has to be caught before anything is saved.
 */
public final class NulCharacters {

    private NulCharacters() {
    }

    /**
     * Where the first NUL is, for example {@code definition.tasks[0].params.text}, or empty if there is none.
     * A NUL inside a field name is reported at the object that has the field.
     */
    public static Optional<String> find(JsonNode node) {
        return Optional.ofNullable(find(node, ""));
    }

    private static String find(JsonNode node, String path) {
        if (node.isTextual()) {
            return hasNul(node.textValue()) ? path : null;
        }
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                String found = find(node.get(i), path + "[" + i + "]");
                if (found != null) {
                    return found;
                }
            }
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (hasNul(field.getKey())) {
                return path;
            }
            String found = find(field.getValue(), path.isEmpty() ? field.getKey() : path + "." + field.getKey());
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean hasNul(String text) {
        return text.indexOf('\0') >= 0;
    }
}
