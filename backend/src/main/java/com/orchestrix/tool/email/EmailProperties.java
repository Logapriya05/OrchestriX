package com.orchestrix.tool.email;

import java.net.URI;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for the real email step. Checked at startup, so a half-configured server fails to
 * start instead of failing later in the middle of a run.
 *
 * The provider's key is not here: only the running tool gets it (ToolCredentials).
 *
 * @param allowedRecipients the only addresses a workflow may send to, lower case
 */
@ConfigurationProperties(prefix = "orchestrix.email")
public record EmailProperties(boolean enabled, String from, List<String> allowedRecipients, URI baseUrl) {

    public EmailProperties {
        allowedRecipients = allowedRecipients == null ? List.of()
                : allowedRecipients.stream().map(a -> a.strip().toLowerCase()).filter(a -> !a.isEmpty()).toList();
        if (enabled) {
            require(from != null && !from.isBlank(), "ORCHESTRIX_EMAIL_FROM is not set");
            require(!allowedRecipients.isEmpty(), "ORCHESTRIX_EMAIL_ALLOWED_RECIPIENTS is empty");
            require(baseUrl != null, "orchestrix.email.base-url is not set");
        }
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new IllegalArgumentException("Email is enabled but " + problem);
        }
    }
}
