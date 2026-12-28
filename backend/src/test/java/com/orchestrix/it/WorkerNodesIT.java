package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.api.AdminController;
import com.orchestrix.execution.api.AdminController.LeaseHolder;
import com.orchestrix.execution.api.AdminController.WorkerHealth;
import com.orchestrix.execution.api.AdminController.WorkerNode;
import com.orchestrix.execution.engine.TaskClaimer;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.execution.engine.WorkerHeartbeat;
import com.orchestrix.execution.engine.WorkerPool;
import com.orchestrix.workflow.WorkflowService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The Operations view lists every worker process, not only the one inside the node that answers. */
class WorkerNodesIT extends IntegrationTestBase {

    @Autowired AdminController admin;
    @Autowired WorkerHeartbeat heartbeat;
    @Autowired TaskWorker worker;
    @Autowired WorkerPool pool;
    @Autowired TaskClaimer claimer;
    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ObjectMapper mapper;

    @Test
    void listsThisWorkerTheOtherWorkersAndTheSilentOnes() {
        // "a-crashed" sorts first by name, so this also shows that living workers come first.
        insertNode("a-crashed", 8, WorkerHeartbeat.ALIVE_SECONDS + 5);
        insertNode("another-node", 2, WorkerHeartbeat.ALIVE_SECONDS - 10);
        heartbeat.beat();

        assertThat(admin.health(ADMIN).workers())
                .extracting(WorkerNode::workerId, WorkerNode::slots, WorkerNode::alive)
                .containsExactly(
                        tuple("another-node", 2, true),
                        tuple(worker.workerId(), pool.concurrency(), true),
                        tuple("a-crashed", 8, false));
    }

    @Test
    void anApiOnlyNodeListsTheWorkersButNotItself() {
        // The base class switches the worker off, so this node writes no heartbeat.
        insertNode("another-node", 2, 0);

        WorkerHealth health = admin.health(ADMIN);

        assertThat(health.localWorkerEnabled()).isFalse();
        assertThat(health.workers()).extracting(WorkerNode::workerId).containsExactly("another-node");
    }

    @Test
    void withoutAnyWorkerTheListIsEmpty() {
        assertThat(admin.health(ADMIN).workers()).isEmpty();
    }

    @Test
    void otherWorkspacesSeeTheWorkersButNotWhatTheyRun() throws Exception {
        insertNode("another-node", 2, 0);
        long wf = workflows.create(ADMIN, "held", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[
                  {"id":"one","type":"text.transform","params":{"operation":"UPPERCASE","text":"hello"}}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        executions.start(ADMIN, wf, null);
        assertThat(claimer.claimNext("another-node#1", 30_000)).isPresent();

        // The page joins the two lists by worker id, so the slot suffix must be gone.
        assertThat(admin.health(ADMIN).leaseHolders()).containsExactly(new LeaseHolder("another-node", 1));
        WorkerHealth outsider = admin.health(OUTSIDER);
        assertThat(outsider.workers()).extracting(WorkerNode::workerId).containsExactly("another-node");
        // Exactly these fields: anything added here would be visible to every workspace.
        assertThat(mapper.valueToTree(outsider.workers().getFirst()).fieldNames()).toIterable()
                .containsExactlyInAnyOrder("workerId", "slots", "lastSeenAt", "alive");
        assertThat(outsider.leaseHolders()).isEmpty();
        assertThat(outsider.workspaceTaskCounts()).isEmpty();
    }

    private void insertNode(String id, int slots, int secondsAgo) {
        jdbc.update("INSERT INTO worker_nodes VALUES (?, ?, now() - make_interval(secs => ?))", id, slots, secondsAgo);
    }
}
