package com.orchestrix.it;

import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Full Spring context against a real PostgreSQL (Flyway migrations + demo seed applied).
 * Runs only when ORCHESTRIX_IT_DB=true; point ORCHESTRIX_TEST_DB_URL at a disposable database
 * (default jdbc:postgresql://localhost:5432/orchestrix_test). Testcontainers replaces this in Phase 2.
 * The background worker is disabled so each test drives claims, completions and recovery itself.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "ORCHESTRIX_IT_DB", matches = "true")
@TestPropertySource(properties = {
        "spring.datasource.url=${ORCHESTRIX_TEST_DB_URL:jdbc:postgresql://localhost:5432/orchestrix_test}",
        "orchestrix.worker.enabled=false",
        "orchestrix.retry.base-delay-ms=0",
        "orchestrix.retry.max-delay-ms=0"
})
public abstract class IntegrationTestBase {

    protected static final WorkspaceContext ADMIN = new WorkspaceContext(1L, 1L, WorkspaceRole.ADMIN);
    protected static final WorkspaceContext MEMBER = new WorkspaceContext(1L, 2L, WorkspaceRole.MEMBER);
    protected static final WorkspaceContext OUTSIDER = new WorkspaceContext(2L, 3L, WorkspaceRole.ADMIN);

    @Autowired
    protected JdbcTemplate jdbc;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("""
                TRUNCATE audit_events, outbox_events, approval_requests, task_dependencies, task_executions,
                         workflow_executions, workflow_proposals, ai_requests, workflow_versions, workflow_definitions
                RESTART IDENTITY CASCADE""");
        jdbc.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (1, 2, 'MEMBER') ON CONFLICT DO NOTHING");
    }
}
