package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.observability.TaskTelemetry;

class WorkItemTracingTest {
    static final String PARENT = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";

    @Test
    void workDispatchPersistsHttpParentAndPropagatesOpaqueWorkIdentityWithoutReplacingOnReplay()
            throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            var traces = new ApiTaskSubmissionTracingTest.Traces();
            traces.install(f);
            String work = f.create("PRIVATE_WORK_GOAL"), input = f.append(work);
            long revision = f.revision(work);
            var receipt = f.work.dispatch(f.caller, work, input, revision, f.request(), PARENT);
            String task = f.task(receipt),
                    run =
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    task);
            var span = traces.spans.getFirst();
            assertEquals(PARENT, span.parent());
            assertEquals("agent.work.dispatch", span.operation());
            assertEquals(work, span.tags().get("langfuse.trace.metadata.work_id"));
            assertEquals("true", span.tags().get("api.committed"));
            String saved = f.base.store.traceParent(run);
            assertEquals(span.scope().parent(), saved);
            var tags = new TaskTelemetry(f.base.db, traces.execution).loadRun(run).attributes();
            assertEquals(work, tags.get("langfuse.observation.metadata.work_id"));
            assertEquals(input, tags.get("langfuse.observation.metadata.work_input_id"));
            assertEquals(
                    receipt.get("attempt_id"),
                    tags.get("langfuse.observation.metadata.work_attempt_id"));
            assertFalse(tags.toString().contains("PRIVATE_WORK_GOAL"));
            assertEquals(
                    receipt,
                    f.work.dispatch(
                            f.caller,
                            work,
                            input,
                            revision,
                            f.request(),
                            "00-" + "3".repeat(32) + "-" + "4".repeat(16) + "-01"));
            assertEquals(saved, f.base.store.traceParent(run));
            assertEquals(1, traces.spans.size());
        }
    }

    @Test
    void workSpanIsNotMarkedCommittedWhenOuterBusinessTransactionRollsBack() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            var traces = new ApiTaskSubmissionTracingTest.Traces();
            traces.install(f);
            String work = f.create("goal"), input = f.append(work);
            long revision = f.revision(work);
            var transaction =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            transaction.execute(
                                    status -> {
                                        f.work.dispatch(
                                                f.caller,
                                                work,
                                                input,
                                                revision,
                                                f.request(),
                                                PARENT);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_attempt", Integer.class));
            assertNotEquals("true", traces.spans.getFirst().tags().get("api.committed"));
            verify(traces.spans.getFirst().scope()).close();
        }
    }
}
