package com.orchestrix.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
 * This compares the variables application.yml reads with the ones Compose passes. It also keeps every
 * published port on this computer, and the database and Grafana without a default password.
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
    private static final Set<String> READ_BY_LIBRARIES = Set.of("ANTHROPIC_API_KEY", "MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT");

    private Map<String, Map<String, Object>> services;
    private Map<String, Object> environment;

    @BeforeEach
    void readCompose() throws IOException {
        Map<String, Map<String, Map<String, Object>>> compose =
                new Yaml().load(Files.readString(Path.of("../docker-compose.yml")));
        services = compose.get("services");
        environment = environmentOf("app");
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

    /** Without an address in front, Docker publishes a port on every network interface of the computer. */
    @Test
    void everyPortIsPublishedOnLoopbackOnly() {
        List<String> ports = services.values().stream()
                .flatMap(service -> ((List<?>) service.getOrDefault("ports", List.of())).stream())
                .map(String::valueOf).toList();

        assertThat(ports).hasSize(7).allSatisfy(port -> assertThat(port).startsWith("127.0.0.1:"));
    }

    /** Without an admin account and without any way to sign in, there is no password to protect. */
    @Test
    void grafanaHasNoAdminAccountAndNoSignIn() {
        assertThat(environmentOf("grafana"))
                .containsEntry("GF_SECURITY_DISABLE_INITIAL_ADMIN_CREATION", "true")
                .containsEntry("GF_AUTH_DISABLE_LOGIN_FORM", "true")
                .containsEntry("GF_AUTH_BASIC_ENABLED", "false")
                .containsEntry("GF_AUTH_ANONYMOUS_ORG_ROLE", "Viewer")
                .doesNotContainKey("GF_SECURITY_ADMIN_PASSWORD");
    }

    /** ":?" makes Compose stop when the password is missing or empty. A default would be public. */
    @Test
    void theDatabasePasswordIsRequiredAndHasNoDefault() throws IOException {
        assertThat(environmentOf("db").get("POSTGRES_PASSWORD")).asString().startsWith("${ORCHESTRIX_DB_PASSWORD:?");
        assertThat(environment.get("ORCHESTRIX_DB_PASSWORD")).asString().startsWith("${ORCHESTRIX_DB_PASSWORD:?");
        assertThat(Files.readString(Path.of("src/main/resources/application.yml"))).contains("${ORCHESTRIX_DB_PASSWORD:}");
        assertThat(Files.readAllLines(Path.of("../.env.example"))).contains("ORCHESTRIX_DB_PASSWORD=");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> environmentOf(String service) {
        return (Map<String, Object>) services.get(service).get("environment");
    }
}
