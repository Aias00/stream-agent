package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.infrastructure.execution.WorkflowNotifications;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

class WorkflowCoordinationRaceTest {
    private static void await(CountDownLatch latch) {
        try {
            assertTrue(
                    latch.await(5, TimeUnit.SECONDS),
                    "Concurrent operation did not reach its transaction boundary");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static long revision(ApiWorkflowsTest.Fixture f, String id) {
        return ((Number) f.flows.view(f.caller, id).get("revision")).longValue();
    }

    private static int activeChildren(ApiWorkflowsTest.Fixture f, String id) {
        return f.base.db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_workflow_node n JOIN agent_api_task t ON"
                        + " t.task_id=n.task_id JOIN agent_run r ON r.run_id=t.run_id WHERE"
                        + " n.workflow_id=? AND r.status IN ('CREATED','RUNNING')",
                Integer.class,
                id);
    }

    private static int terminalEvents(ApiWorkflowsTest.Fixture f, String task) {
        return f.base.db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND event_type IN"
                        + " ('task.completed','task.failed','task.cancelled','task.expired')",
                Integer.class,
                task);
    }

    @Test
    void cancellationAndLastNodeDispatchSerializeInEitherOrderWithoutLeavingLiveChildren()
            throws Exception {
        for (boolean cancellationFirst : List.of(true, false))
            try (var f = new ApiWorkflowsTest.Fixture();
                    var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                String id = f.submit(ApiWorkflowsTest.chain());
                f.flows.scan();
                f.complete(id, "a", "{\"answer\":\"ready\"}");
                var entered = new CountDownLatch(1);
                var contender = new AtomicReference<Future<?>>();
                long revision = revision(f, id);
                f.base.store.transaction(
                        () -> {
                            // The winner retains the real tenant/workflow locks until the outer
                            // commit.
                            // The second operation starts while those locks are held; no timing
                            // sleeps.
                            if (cancellationFirst)
                                f.flows.cancel(f.caller, id, revision, "cancel-before-dispatch");
                            else {
                                f.coordinator().scan();
                                assertNotNull(f.child(id, "b"));
                            }
                            contender.set(
                                    threads.submit(
                                            () -> {
                                                entered.countDown();
                                                if (cancellationFirst) f.coordinator().scan();
                                                else
                                                    f.flows.cancel(
                                                            f.caller,
                                                            id,
                                                            revision(f, id),
                                                            "cancel-after-dispatch");
                                            }));
                            await(entered);
                            return true;
                        });
                contender.get().get(10, TimeUnit.SECONDS);
                f.coordinator().scan();
                assertEquals("CANCELLED", f.status(id));
                assertEquals(0, activeChildren(f, id));
                assertEquals(cancellationFirst ? 1 : 2, f.count("agent_api_task"));
                assertEquals(cancellationFirst ? 1 : 2, f.count("agent_run"));
                if (cancellationFirst) {
                    assertNull(f.child(id, "b"));
                    assertEquals(
                            "SKIPPED",
                            f.base.db.queryForObject(
                                    "SELECT status FROM agent_api_workflow_node WHERE workflow_id=?"
                                            + " AND node_id='b'",
                                    String.class,
                                    id));
                } else {
                    String task = f.child(id, "b");
                    assertEquals("CANCELLED", f.base.store.run(f.run(task)).status());
                    assertEquals(1, terminalEvents(f, task));
                    assertNull(f.base.store.claim(f.run(task), "late-worker", 60000));
                }
            }
    }

    @Test
    void workflowCreationNotificationWaitsForOutermostCommitAndRollbackPublishesNothing()
            throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            var notifications = mock(WorkflowNotifications.class);
            ReflectionTestUtils.setField(f.flows, "notifications", notifications);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        String id = f.submit(ApiWorkflowsTest.chain());
                                        assertEquals("QUEUED", f.status(id));
                                        verifyNoInteractions(notifications);
                                        throw new IllegalStateException("outer rollback");
                                    }));
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_api_workflow_node"));
            verifyNoInteractions(notifications);
            f.base.store.transaction(
                    () -> {
                        f.submit(ApiWorkflowsTest.chain());
                        verifyNoInteractions(notifications);
                        return true;
                    });
            verify(notifications, times(1)).committed();
            assertEquals(1, f.count("agent_api_workflow"));
            assertEquals(2, f.count("agent_api_workflow_node"));
        }
    }

    @Test
    void childTerminalNotificationIsCommitOnlyAndFencedRepeatCannotNotifyTwice() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            String id = f.submit(ApiWorkflowsTest.chain());
            f.flows.scan();
            String task = f.child(id, "a"), runId = f.run(task);
            var run = f.base.store.claim(runId, "worker", 60000);
            assertNotNull(run);
            var notifications = mock(WorkflowNotifications.class);
            ReflectionTestUtils.setField(f.base.store, "workflowNotifications", notifications);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.base.store.complete(run, "{\"answer\":\"ready\"}");
                                        verifyNoInteractions(notifications);
                                        throw new IllegalStateException("outer rollback");
                                    }));
            assertEquals("RUNNING", f.base.store.run(runId).status());
            assertEquals(0, terminalEvents(f, task));
            assertEquals(
                    "PENDING",
                    f.base.db.queryForObject(
                            "SELECT result_status FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task));
            verifyNoInteractions(notifications);
            f.base.store.transaction(
                    () -> {
                        f.base.store.complete(run, "{\"answer\":\"ready\"}");
                        verifyNoInteractions(notifications);
                        return true;
                    });
            verify(notifications, times(1)).committed();
            assertEquals("COMPLETED", f.base.store.run(runId).status());
            assertEquals(1, terminalEvents(f, task));
            f.base.store.complete(run, "{\"answer\":\"repeated\"}");
            verify(notifications, times(1)).committed();
            assertEquals(1, terminalEvents(f, task));
            assertEquals(
                    "ready",
                    ((com.fasterxml.jackson.databind.JsonNode)
                                    f.tasks.result(f.caller, task).get("data"))
                            .path("answer")
                            .asText());
        }
    }

    @Test
    void concurrentFinalChildCompletionAndParentCancellationKeepOneConsistentTerminalOutcome()
            throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = f.submit(ApiWorkflowsTest.chain());
            f.flows.scan();
            f.complete(id, "a", "{\"answer\":\"ready\"}");
            f.flows.scan();
            String task = f.child(id, "b"), runId = f.run(task);
            var run = f.base.store.claim(runId, "last-worker", 60000);
            assertNotNull(run);
            long revision = revision(f, id);
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var completed =
                    threads.submit(
                            () -> {
                                ready.countDown();
                                await(start);
                                f.base.store.complete(run, "{\"answer\":\"final\"}");
                            });
            var cancelled =
                    threads.submit(
                            () -> {
                                ready.countDown();
                                await(start);
                                return f.flows.cancel(f.caller, id, revision, "cancel-race");
                            });
            await(ready);
            start.countDown();
            completed.get(10, TimeUnit.SECONDS);
            cancelled.get(10, TimeUnit.SECONDS);
            f.coordinator().scan();
            String parent = f.status(id), child = f.base.store.run(runId).status();
            assertTrue(Set.of("COMPLETED", "CANCELLED").contains(parent));
            assertTrue(Set.of("COMPLETED", "CANCELLED").contains(child));
            assertEquals(0, activeChildren(f, id));
            assertEquals(2, f.count("agent_run"));
            assertEquals(1, terminalEvents(f, task));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_transition WHERE run_id=? AND"
                                    + " kind='RUN' AND to_status IN ('COMPLETED','CANCELLED')",
                            Integer.class,
                            runId));
            assertEquals(
                    child,
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " node_id='b'",
                            String.class,
                            id));
            assertFalse(
                    f.base.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
            if (parent.equals("COMPLETED")) {
                assertEquals("COMPLETED", child);
                assertEquals(
                        "final",
                        ((com.fasterxml.jackson.databind.JsonNode)
                                        f.flows.result(f.caller, id).get("data"))
                                .path("answer")
                                .asText());
            } else
                assertEquals(
                        "WORKFLOW_HAS_NO_RESULT",
                        assertThrows(ApiProblem.class, () -> f.flows.result(f.caller, id)).code);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
    void mysqlRepeatableReadCancellationUsesCommittedChildFactsInsteadOfAnOlderReadView()
            throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = f.submit(ApiWorkflowsTest.chain());
            f.flows.scan();
            f.complete(id, "a", "{\"answer\":\"ready\"}");
            f.flows.scan();
            String task = f.child(id, "b"), runId = f.run(task);
            var run = f.base.store.claim(runId, "mysql-final-worker", 60000);
            assertNotNull(run);
            long revision = revision(f, id);
            var transaction =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            transaction.execute(
                    status -> {
                        // Establish a real InnoDB consistent read before the other connection
                        // commits.
                        assertEquals(
                                "RUNNING",
                                f.base.db.queryForObject(
                                        "SELECT status FROM agent_run WHERE run_id=?",
                                        String.class,
                                        runId));
                        var finished =
                                threads.submit(
                                        () ->
                                                f.base.store.complete(
                                                        run,
                                                        "{\"answer\":\"committed-on-other-connection\"}"));
                        assertDoesNotThrow(() -> finished.get(10, TimeUnit.SECONDS));
                        assertEquals(
                                "RUNNING",
                                f.base.db.queryForObject(
                                        "SELECT status FROM agent_run WHERE run_id=?",
                                        String.class,
                                        runId),
                                "Fixture must retain its older RR snapshot");
                        f.flows.cancel(f.caller, id, revision, "mysql-late-cancel");
                        assertEquals("COMPLETED", f.status(id));
                        assertEquals(
                                "COMPLETED",
                                f.base.db.queryForObject(
                                        "SELECT status FROM agent_api_workflow_node WHERE"
                                                + " workflow_id=? AND node_id='b'",
                                        String.class,
                                        id));
                        assertEquals(
                                "committed-on-other-connection",
                                ((com.fasterxml.jackson.databind.JsonNode)
                                                f.flows.result(f.caller, id).get("data"))
                                        .path("answer")
                                        .asText());
                        return true;
                    });
            assertEquals("COMPLETED", f.status(id));
            assertEquals("COMPLETED", f.base.store.run(runId).status());
            assertEquals(0, activeChildren(f, id));
            assertEquals(1, terminalEvents(f, task));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " status='DISPATCHED'",
                            Integer.class,
                            id));
        }
    }
}
