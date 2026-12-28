package com.orchestrix.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * A setting that docker-compose.yml does not pass to the app container is ignored there without any message.
 * This compares the variables application.yml reads with the ones Compose passes.
 */
class ComposeEnvironmentTest {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Z][A-Z0-9_]*)");

    /** Compose sets these itself: the database is another container, and Flyway keeps the no-accounts default. */
    private static final Set<String> SET_BY_COMPOSE = Set.of("ORCHESTRIX_DB_URL", "ORCHESTRIX_DB_USER",
            "ORCHESTRIX_DB_PASSWORD", "ORCHESTRIX_FLYWAY_LOCATIONS");

    /** The server port is only the published port. The Compose broker cannot be reached from the container. */
    private static final Set<String> NOT_PASSED = Set.of("ORCHESTRIX_SERVER_PORT", "ORCHESTRIX_KAFKA_ENABLED",
            "ORCHESTRIX_KAFKA_BOOTSTRAP", "ORCHESTRIX_KAFKA_TOPIC", "ORCHESTRIX_OUTBOX_PUBLISH_MS");

    /** Read by the Anthropic SDK and by Spring Boot, so application.yml does not name them. */
    private static final Set<String> READ_BY_LIBRARIES = Set.of("ANTHROPIC_API_KEY", "MANAGEMENT_OTLP_TRACING_ENDPOINT");

    private Map<String, Object> environment;

    @BeforeEach
    void readCompose() throws IOException {
        Map<String, Map<String, Map<String, Map<String, Object>>>> compose =
                new Yaml().load(Files.readString(Path.of("../docker-compose.yml")));
        environment = compose.get("services").get("app").get("environment");
    }

    @Test
    void everySettingTheAppReadsIsPassedOrLeftOutOnPurpose() throws IOException {
        Set<String> expected = VARIABLE.matcher(Files.readString(Path.of("src/main/resources/application.yml")))
                .results().map(match -> match.group(1)).collect(Collectors.toCollection(TreeSet::new));
        expected.addAll(READ_BY_LIBRARIES);
        expected.removeAll(NOT_PASSED);

        assertThat(environment.keySet()).containsExactlyInAnyOrderElementsOf(expected);
    }

    /** A value here would hide the default in application.yml, or put a secret in the repository. */
    @Test
    void passedSettingsHaveNoValueInTheComposeFile() {
        assertThat(environment).allSatisfy((name, value) -> {
            if (SET_BY_COMPOSE.contains(name)) {
                assertThat(value).as(name).isNotNull();
            } else {
                assertThat(value).as(name).isNull();
            }
        });
    }

    @Test
    void demoAccountsStayOptIn() {
        assertThat(environment.get("ORCHESTRIX_FLYWAY_LOCATIONS"))
                .isEqualTo("${ORCHESTRIX_FLYWAY_LOCATIONS:-classpath:db/migration}");
    }
}
