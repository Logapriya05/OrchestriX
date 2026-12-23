package com.orchestrix.tool;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param credentials tool name -> credential name -> secret */
@ConfigurationProperties(prefix = "orchestrix.tools")
public record ToolSettings(Map<String, Map<String, String>> credentials) {

    public ToolSettings {
        credentials = credentials == null ? Map.of() : credentials;
    }

    /** Leaves the secrets out, so logging the settings cannot leak them. */
    @Override
    public String toString() {
        return "ToolSettings[credentials for " + credentials.keySet() + "]";
    }
}
