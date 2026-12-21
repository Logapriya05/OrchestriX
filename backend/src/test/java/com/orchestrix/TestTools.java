package com.orchestrix;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.tool.ToolRegistry;
import com.orchestrix.tool.handlers.ArithmeticTool;
import com.orchestrix.tool.handlers.MockHttpTool;
import com.orchestrix.tool.handlers.MockNotifyTool;
import com.orchestrix.tool.handlers.TextTransformTool;
import java.util.List;

/** Builds the real tool registry without Spring, for fast unit tests. */
public final class TestTools {

    private TestTools() {
    }

    public static ToolRegistry registry() {
        return new ToolRegistry(List.of(new TextTransformTool(), new ArithmeticTool(), new MockHttpTool(),
                new MockNotifyTool()));
    }

    public static ObjectMapper mapper() {
        return new ObjectMapper().findAndRegisterModules();
    }
}
