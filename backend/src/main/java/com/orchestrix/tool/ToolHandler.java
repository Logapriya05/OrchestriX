package com.orchestrix.tool;

import java.util.List;
import java.util.Map;

/**
 * A registered, server-side task implementation. There is deliberately no generic
 * "run command" or "fetch URL" handler: the only things a workflow can do are the
 * handlers compiled into this application.
 */
public interface ToolHandler {

    ToolDefinition definition();

    /** Server-side parameter schema check. Returns human-readable errors; empty means valid. */
    List<String> validateParams(Map<String, Object> params);

    /** Runs the tool. Output must be a small JSON-serializable map; put the main value under "result". */
    Map<String, Object> execute(ToolContext context) throws ToolException;
}
