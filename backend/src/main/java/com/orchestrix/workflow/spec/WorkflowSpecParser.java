package com.orchestrix.workflow.spec;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * Strict JSON -> WorkflowSpec conversion. Unknown fields are an error rather than silently
 * ignored, because the input may come from an AI model and must match the schema exactly.
 */
@Component
public class WorkflowSpecParser {

    /** Checked on the compact JSON when a definition is stored, see WorkflowService. */
    public static final int MAX_DEFINITION_CHARS = 64_000;

    private final ObjectMapper mapper;

    public WorkflowSpecParser(ObjectMapper objectMapper) {
        this.mapper = objectMapper.copy()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    }

    /**
     * For JSON that is already stored. It has no size check: PostgreSQL returns JSON with extra spaces, so a
     * definition that was accepted at the limit comes back longer than the limit.
     */
    public WorkflowSpec parse(String json) {
        if (json == null || json.isBlank()) {
            throw new WorkflowSpecParseException("Workflow definition is empty");
        }
        try {
            return parse(mapper.readTree(json));
        } catch (JsonProcessingException e) {
            throw new WorkflowSpecParseException("Workflow definition is not valid JSON: " + e.getOriginalMessage());
        }
    }

    public WorkflowSpec parse(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new WorkflowSpecParseException("Workflow definition must be a JSON object");
        }
        try {
            return mapper.treeToValue(node, WorkflowSpec.class);
        } catch (JsonProcessingException e) {
            throw new WorkflowSpecParseException("Workflow definition does not match the schema: " + e.getOriginalMessage());
        }
    }

    public String toJson(WorkflowSpec spec) {
        try {
            return mapper.writeValueAsString(spec);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static class WorkflowSpecParseException extends RuntimeException {
        public WorkflowSpecParseException(String message) {
            super(message);
        }
    }
}
