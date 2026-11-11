package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.observability.*;

import java.util.*;

class ApiTaskSubmissionTracingTest {
    private static final String HTTP_PARENT = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
    private static final String RETRY_PARENT =
            "00-" + "3".repeat(32) + "-" + "4".repeat(16) + "-01";
    private static final String PRIVATE = "PRIVATE_PAYLOAD_AND_REFERENCE";

    record Recorded(
            String operation,
            String parent,
            Map<String, String> tags,
            ExecutionTelemetry.Scope scope) {}

    static final class Traces {
        final ExecutionTelemetry execution = mock(ExecutionTelemetry.class);
        final List<Recorded> spans = new ArrayList<>();

        Traces() {
            when(execution.detached(anyString(), anyString(), anyMap()))
                    .thenAnswer(
                            call -> {
                                String parent = call.getArgument(1);
                                var scope = mock(ExecutionTelemetry.Scope.class);
                                Map<String, String> tags = new HashMap<>(call.getArgument(2));
                                String trace =
                                        ExecutionTelemetry.validParent(parent)
                                                ? parent.substring(3, 35)
                                                : "5".repeat(32);
                                when(scope.parent())
                                        .thenReturn(
                                                "00-"
                                                        + trace
                                                        + "-"
                                                        + String.format("%016x", spans.size() + 10)
                                                        + "-01");
                                doAnswer(
                                                tag -> {
                                                    tags.put(
                                                            tag.getArgument(0), tag.getArgument(1));
                                                    return null;
                                                })
                                        .when(scope)
                                        .tag(anyString(), anyString());
                                spans.add(new Recorded(call.getArgument(0), parent, tags, scope));
                                return scope;
                            });
        }

        void install(ApiPlatformTest.Fixture f) {
            ReflectionTestUtils.setField(
                    f.tasks, "telemetry", new TaskTelemetry(f.base.db, execution));
        }
    }

    @Test
    void admissionPersistsItsSpanAndIdempotentReplayLinksOriginalWithoutReplacingIt()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var traces = new Traces();
            traces.install(f);
            var request =
                    new ApiTasks.Request(
                            "generate.text",
                            "1",
                            ApiPlatformTest.JSON.createObjectNode().put("text", PRIVATE),
                            ApiPlatformTest.JSON.createObjectNode().put("menu", PRIVATE));
            var first =
                    f.tasks.submit(
                            caller,
                            "PRIVATE_IDEMPOTENCY_KEY",
                            () -> {
                                assertEquals(1, traces.spans.size());
                                return request;
                            },
                            1,
                            HTTP_PARENT);
            String task = (String) first.get("id"),
                    run =
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    task);
            var accepted = traces.spans.getFirst();
            String persisted = f.base.store.traceParent(run);
            assertEquals("agent.api.submit", accepted.operation());
            assertEquals(HTTP_PARENT, accepted.parent());
            assertEquals(accepted.scope().parent(), persisted);
            assertEquals("true", accepted.tags().get("api.committed"));
            assertEquals("false", accepted.tags().get("api.idempotent_replay"));
            assertEquals(task, accepted.tags().get("api.task_id"));
            assertEquals(run, accepted.tags().get("run.id"));
            verify(accepted.scope()).close();
            assertEquals(
                    task,
                    f.tasks
                            .submit(
                                    caller,
                                    "PRIVATE_IDEMPOTENCY_KEY",
                                    () -> request,
                                    1,
                                    RETRY_PARENT)
                            .get("id"));
            assertEquals(
                    1, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(persisted, f.base.store.traceParent(run));
            assertEquals(3, traces.spans.size());
            var retried = traces.spans.get(1);
            var linked = traces.spans.get(2);
            assertEquals(RETRY_PARENT, retried.parent());
            assertEquals("true", retried.tags().get("api.idempotent_replay"));
            assertEquals(persisted.substring(3, 35), retried.tags().get("api.original_trace_id"));
            assertEquals("agent.api.submit.replay", linked.operation());
            assertEquals(persisted, linked.parent());
            assertEquals(run, linked.tags().get("run.id"));
            assertEquals(RETRY_PARENT.substring(3, 35), linked.tags().get("api.request_trace_id"));
            for (var span : traces.spans) {
                assertFalse(span.tags().toString().contains("PRIVATE_"));
                verify(span.scope()).close();
                verify(span.scope(), never()).error(anyString());
            }
        }
    }

    @Test
    void parsingFailureIsObservedBeforeAnyTaskIsCommitted() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var traces = new Traces();
            traces.install(f);
            var failure =
                    assertThrows(
                            ApiProblem.class,
                            () ->
                                    f.tasks.submit(
                                            caller,
                                            "key",
                                            () ->
                                                    f.tasks.request(
                                                            ApiPlatformTest.JSON
                                                                    .createObjectNode()),
                                            1,
                                            HTTP_PARENT));
            assertEquals(400, failure.status);
            assertEquals(
                    0, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            var failed = traces.spans.getFirst();
            verify(failed.scope()).error("operation_failed");
            verify(failed.scope()).close();
            assertFalse(failed.tags().containsKey("api.committed"));
        }
    }

    @Test
    void enclosingRollbackNeverReportsCommittedAndClosesOnlyAfterCompletion() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var traces = new Traces();
            traces.install(f);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            tx.execute(
                                    status -> {
                                        f.tasks.submit(
                                                caller, "rollback", f::request, 1, HTTP_PARENT);
                                        verify(traces.spans.getFirst().scope(), never()).close();
                                        assertFalse(
                                                traces.spans
                                                        .getFirst()
                                                        .tags()
                                                        .containsKey("api.committed"));
                                        throw new IllegalStateException(PRIVATE);
                                    }));
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    0, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            var rolledBack = traces.spans.getFirst();
            verify(rolledBack.scope()).error("operation_failed");
            verify(rolledBack.scope()).close();
            assertFalse(rolledBack.tags().containsKey("api.committed"));
        }
    }

    @Test
    void exporterFailureDoesNotRejectAdmissionAndKeepsValidIncomingParent() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var execution = mock(ExecutionTelemetry.class);
            when(execution.detached(anyString(), anyString(), anyMap()))
                    .thenThrow(new IllegalStateException(PRIVATE));
            ReflectionTestUtils.setField(
                    f.tasks, "telemetry", new TaskTelemetry(f.base.db, execution));
            var task = f.tasks.submit(caller, "fallback", f::request, 1, HTTP_PARENT);
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id"));
            assertEquals(HTTP_PARENT, f.base.store.traceParent(run));
            assertEquals(
                    task.get("id"),
                    f.tasks.submit(caller, "fallback", f::request, 1, RETRY_PARENT).get("id"));
            assertEquals(HTTP_PARENT, f.base.store.traceParent(run));
        }
    }
}
