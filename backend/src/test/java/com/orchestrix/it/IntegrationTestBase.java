package com.orchestrix.it;

import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Full Spring context against a real PostgreSQL 16 started by Testcontainers (Flyway migrations
 * and the opt-in demo seed applied). One container is shared by every integration test class (started
 * once in a static initializer; Ryuk removes it when the JVM exits). Without a Docker daemon the
 * tests are skipped instead of failing, so `mvnw verify` still works on a laptop with Docker off.
 *
 * The background worker is disabled so each test drives claims, completions and recovery itself.
 */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
@TestPropertySource(properties = {
        // Demo accounts are opt-in; these tests sign in with them.
        "ORCHESTRIX_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed",
        // Not the real one (@ServiceConnection supplies that). ThreatModelIT checks that it does not leak.
        "ORCHESTRIX_DB_PASSWORD=it-configured-db-password",
        "orchestrix.worker.enabled=false",
        "orchestrix.retry.base-delay-ms=0",
        "orchestrix.retry.max-delay-ms=0",
        "orchestrix.ai.rate-limit-per-minute=1000",
        "orchestrix.limits.workflow-changes-per-minute=1000"
})
public abstract class IntegrationTestBase {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            // Spring keeps the context of every test class setup open, each with its own connection pool,
            // and together they pass PostgreSQL's default limit of 100.
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300");

    static {
        if (org.testcontainers.DockerClientFactory.instance().isDockerAvailable()) {
            POSTGRES.start();
        }
    }

    protected static final WorkspaceContext ADMIN = new WorkspaceContext(1L, 1L, WorkspaceRole.ADMIN);
    protected static final WorkspaceContext MEMBER = new WorkspaceContext(1L, 2L, WorkspaceRole.MEMBER);
    protected static final WorkspaceContext OUTSIDER = new WorkspaceContext(2L, 3L, WorkspaceRole.ADMIN);

    @Autowired
    protected JdbcTemplate jdbc;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("""
                TRUNCATE audit_events, outbox_events, inbox_events, approval_requests, task_dependencies, task_executions,
                         workflow_executions, workflow_proposals, ai_requests, workflow_versions, workflow_definitions,
                         worker_nodes
                RESTART IDENTITY CASCADE""");
        jdbc.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (1, 2, 'MEMBER') ON CONFLICT DO NOTHING");
    }
}
