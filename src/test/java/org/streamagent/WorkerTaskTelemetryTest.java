package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.observability.*;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.*;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.*;

/** Real SQL claim/output/completion, with a deterministic dialogue and recording exporter. */
class WorkerTaskTelemetryTest {
    private static final String PARENT = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";

    @Test
    void queueAndOneAggregatedOutputSpanConnectToTheAcceptedTask() throws Exception {
        try (var f =
                new Fixture(
                        Flux.just(chunk("{\"answer\":\""), chunk("PRIVATE_RESULT"), chunk("\"}"))
                                .delayElements(Duration.ofMillis(40)))) {
            // A recovered attempt's queue starts at the latest durable CREATED transition,
            // not at the original submission's much older creation time.
            long queued = f.api.base.store.now() - 2000;
            f.api.base.db.update(
                    "UPDATE agent_run SET created_at=? WHERE run_id=?", queued - 5000, f.run);
            f.api.base.db.update(
                    "UPDATE agent_run_transition SET occurred_at=? WHERE run_id=? AND kind='RUN'"
                            + " AND to_status='CREATED'",
                    queued,
                    f.run);
            f.execute();
            assertEquals("COMPLETED", f.store.run(f.run).status());
            var queue = f.traces.only("agent.task.queue");
            var execution = f.traces.only("agent.run");
            var output = f.traces.only("agent.task.output");
            var complete = f.traces.only("agent.task.complete");
            assertEquals(PARENT, queue.parent);
            assertEquals(PARENT, execution.parent);
            assertEquals(queued, queue.startedAt);
            assertEquals(f.store.run(f.run).startedAt(), queue.endedAt.get());
            assertEquals(execution.scope.parent(), output.parent);
            assertEquals(execution.scope.parent(), complete.parent);
            assertEquals(execution.scope.parent(), f.traces.only("agent.stage.context").parent);
            long writes =
                    f.api.base.db.queryForObject(
                            "SELECT output_seq FROM agent_run WHERE run_id=?", Long.class, f.run);
            assertTrue(writes >= 2, "the fixture must exercise several commits");
            assertEquals(Long.toString(writes), output.tags.get("output.write_attempts"));
            assertEquals(Long.toString(writes), output.tags.get("output.committed_writes"));
            assertEquals("0", output.tags.get("output.failed_writes"));
            assertEquals("1", output.tags.get("output.first_sequence"));
            assertEquals(Long.toString(writes), output.tags.get("output.last_sequence"));
            assertTrue(Double.parseDouble(output.tags.get("output.database_duration_ms")) >= 0);
            assertEquals("true", complete.tags.get("task.persistence.applied"));
            assertEquals("VALIDATED", complete.tags.get("result.validation"));
            assertEquals(f.task, f.runtimeMetadata.get().get("api.task_id"));
            assertEquals(f.task, f.modelContext.get().correlation().get("api.task_id"));
            for (var span : f.traces.spans) {
                if (span.operation.startsWith("agent.")) {
                    assertEquals(f.task, span.tags.get("api.task_id"), span.operation);
                    assertEquals("alpha", span.tags.get("api.client_id"), span.operation);
                }
                assertFalse(span.tags.toString().contains("PRIVATE_"));
                assertTrue(span.closed.get());
            }
            verify(f.tasks, times(2)).outputPosition(eq(f.run), anyLong());
            assertTrue(ExecutionTelemetry.correlation().isEmpty());
        }
    }

    @Test
    void invalidApiJsonRemainsDurablyFailedAndMarksCompletionAndRunTraces() throws Exception {
        try (var f = new Fixture(Flux.just(chunk("PRIVATE_INVALID_JSON")))) {
            f.execute();
            assertEquals("COMPLETED", f.store.run(f.run).status());
            assertEquals(
                    "INVALID",
                    f.api.base.db.queryForObject(
                            "SELECT result_status FROM agent_api_task WHERE task_id=?",
                            String.class,
                            f.task));
            var complete = f.traces.only("agent.task.complete");
            assertEquals("true", complete.tags.get("task.persistence.applied"));
            assertEquals("INVALID", complete.tags.get("result.validation"));
            verify(complete.scope).error("operation_failed");
            verify(f.traces.only("agent.run").scope).error("result_validation_failed");
            assertEquals(
                    0,
                    f.traces.count("agent.task.fail"),
                    "result validation does not rewrite the native durable outcome");
        }
    }

    @Test
    void fencedCompletionDoesNotClaimAPersistenceSuccess() throws Exception {
        try (var f = new Fixture(Flux.just(chunk("{\"answer\":\"ok\"}")))) {
            // Lose the fence after the execution-context guard, inside the completion attempt.
            doAnswer(
                            call -> {
                                f.api.base.db.update(
                                        "UPDATE agent_run SET execution_epoch=execution_epoch+1"
                                                + " WHERE run_id=?",
                                        f.run);
                                return call.callRealMethod();
                            })
                    .when(f.store)
                    .complete(any(), anyString());
            f.execute();
            assertEquals("RUNNING", f.store.run(f.run).status());
            var complete = f.traces.only("agent.task.complete");
            assertEquals("false", complete.tags.get("task.persistence.applied"));
            assertEquals("false", complete.tags.get("execution.epoch_matches"));
            verify(complete.scope).cancelled();
            verify(f.traces.only("agent.run").scope).cancelled();
            assertFalse(
                    f.traces.only("agent.task.output").tags.containsKey("output.last_sequence"));
        }
    }

    @Test
    void rejectedOutputHasNoCommittedWatermarkAndNeverCompletes() throws Exception {
        try (var f = new Fixture(Flux.just(chunk("{\"answer\":\"ok\"}")))) {
            doReturn(false).when(f.store).output(any(), any());
            f.execute();
            var output = f.traces.only("agent.task.output");
            assertEquals("1", output.tags.get("output.write_attempts"));
            assertEquals("0", output.tags.get("output.committed_writes"));
            assertEquals("0", output.tags.get("output.failed_writes"));
            assertFalse(output.tags.containsKey("output.first_sequence"));
            assertFalse(output.tags.containsKey("output.last_sequence"));
            verify(output.scope).cancelled();
            verify(f.traces.only("agent.run").scope).cancelled();
            verify(f.tasks, never()).outputPosition(anyString(), anyLong());
            verify(f.store, never()).complete(any(), anyString());
        }
    }

    @Test
    void databaseWriteFailureIsObservedAndTheExistingFailureTransactionStillRuns()
            throws Exception {
        try (var f = new Fixture(Flux.just(chunk("{\"answer\":\"ok\"}")))) {
            doThrow(new IllegalStateException("PRIVATE_DATABASE_MESSAGE"))
                    .when(f.store)
                    .output(any(), any());
            f.execute();
            assertEquals("FAILED", f.store.run(f.run).status());
            var output = f.traces.only("agent.task.output");
            assertEquals("1", output.tags.get("output.failed_writes"));
            assertEquals("0", output.tags.get("output.committed_writes"));
            verify(output.scope).error("operation_failed");
            var failure = f.traces.only("agent.task.fail");
            assertEquals("true", failure.tags.get("task.persistence.applied"));
            assertEquals("FAILED", failure.tags.get("task.run_status"));
            assertTrue(failure.closed.get());
            assertFalse(failure.tags.toString().contains("PRIVATE_"));
        }
    }

    @Test
    void failedPersistenceAlsoClosesItsSpanAndReleasesTheWorkerSlot() throws Exception {
        try (var f = new Fixture(Flux.error(new IllegalStateException("PRIVATE_MODEL_MESSAGE")))) {
            doThrow(new IllegalStateException("PRIVATE_DATABASE_MESSAGE"))
                    .when(f.store)
                    .fail(any(), org.mockito.ArgumentMatchers.any(Throwable.class));
            f.execute();
            assertEquals("RUNNING", f.store.run(f.run).status());
            var failure = f.traces.only("agent.task.fail");
            verify(failure.scope).error("operation_failed");
            assertTrue(failure.closed.get());
            assertFalse(failure.tags.containsKey("task.persistence.applied"));
        }
    }

    @Test
    void brokenTelemetryCannotTurnSuccessfulExecutionIntoFailure() throws Exception {
        try (var f = new Fixture(Flux.just(chunk("{\"answer\":\"ok\"}")))) {
            doThrow(new IllegalStateException("exporter unavailable"))
                    .when(f.tasks)
                    .loadRun(anyString());
            doThrow(new IllegalStateException("exporter unavailable"))
                    .when(f.tasks)
                    .start(anyString(), any());
            doThrow(new IllegalStateException("exporter unavailable"))
                    .when(f.tasks)
                    .outputPosition(anyString(), anyLong());
            doThrow(new IllegalStateException("exporter unavailable"))
                    .when(f.tasks)
                    .completionState(anyString(), anyLong());
            f.execute();
            assertEquals("COMPLETED", f.store.run(f.run).status());
            verify(f.store, never()).fail(any(), org.mockito.ArgumentMatchers.any(Throwable.class));
        }
    }

    @Test
    void queueExporterFailureDoesNotBlockDispatchOrCompletion() throws Exception {
        try (var f = new Fixture(Flux.just(chunk("{\"answer\":\"ok\"}")))) {
            doThrow(new IllegalStateException("exporter unavailable"))
                    .when(f.tasks)
                    .interval(anyString(), any(), anyMap(), anyLong(), anyLong());
            f.execute();
            assertEquals("COMPLETED", f.store.run(f.run).status());
            assertEquals(
                    "true",
                    f.traces.only("agent.task.complete").tags.get("task.persistence.applied"));
            verify(f.store, never()).fail(any(), org.mockito.ArgumentMatchers.any(Throwable.class));
        }
    }

    @Test
    void staleMetadataCannotAdvertiseANewerEpochOrItsQueueInterval() throws Exception {
        try (var f = new Fixture(Flux.just(chunk("{\"answer\":\"ok\"}")))) {
            doAnswer(
                            call -> {
                                var link = (TaskTelemetry.Link) call.callRealMethod();
                                var tags = new HashMap<>(link.attributes());
                                tags.put("execution.epoch", "999");
                                tags.put("langfuse.observation.metadata.execution_epoch", "999");
                                return new TaskTelemetry.Link(
                                        link.parent(), tags, link.createdAt(), link.queuedAt());
                            })
                    .when(f.tasks)
                    .loadRun(anyString());
            f.execute();
            assertEquals("COMPLETED", f.store.run(f.run).status());
            assertEquals(0, f.traces.count("agent.task.queue"));
            var run = f.traces.only("agent.run");
            assertEquals("1", run.tags.get("execution.epoch"));
            assertEquals("1", run.tags.get("langfuse.observation.metadata.execution_epoch"));
        }
    }

    private static Models.ChatChunk chunk(String text) {
        return new Models.ChatChunk(text, List.of());
    }

    private static final class Fixture implements AutoCloseable {
        final ApiPlatformTest.Fixture api = new ApiPlatformTest.Fixture("h2");
        final Traces traces = new Traces();
        final DurableStore store = spy(api.base.store);
        final TaskTelemetry tasks = spy(new TaskTelemetry(api.base.db, traces.execution));
        final AtomicReference<Map<String, String>> runtimeMetadata = new AtomicReference<>();
        final AtomicReference<ModelObservations.Context> modelContext = new AtomicReference<>();
        final RunWorker worker;
        final String task, run;
        volatile Runnable beforeComplete = () -> {};

        Fixture(Flux<Models.ChatChunk> chunks) throws Exception {
            api.client("alpha");
            var caller = api.access.authenticate(api.key("alpha").apiKey(), "tasks:create");
            task = (String) api.tasks.submit(caller, "one", api::request, 1, PARENT).get("id");
            run =
                    api.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenReturn(List.of(new Models.Message("user", "PRIVATE_INPUT")));
            var models = mock(Models.class);
            when(models.synthesize(anyString())).thenReturn(Flux.empty());
            var budget = mock(ModelBudget.class);
            when(budget.open(any())).thenReturn(mock(ModelBudget.Scope.class));
            AgentRuntime runtime =
                    new AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                org.streamagent.domain.execution.ExecutionContext execution,
                                List<Models.Message> messages) {
                            runtimeMetadata.set(ExecutionTelemetry.correlation());
                            return new Conversation() {
                                public Flux<Models.ChatChunk> next() {
                                    return Flux.deferContextual(
                                            c -> {
                                                modelContext.set(
                                                        c.get(ModelObservations.Context.class));
                                                return chunks;
                                            });
                                }

                                public boolean continueWith(
                                        String text, List<Models.ToolCall> calls) {
                                    beforeComplete.run();
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.ALL_TURNS;
                                }
                            };
                        }
                    };
            AudioStorage audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            worker =
                    new RunWorker(
                            store,
                            models,
                            audio,
                            10000,
                            traces.execution,
                            "trace-worker",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            ReflectionTestUtils.setField(worker, "taskTelemetry", tasks);
        }

        void execute() {
            worker.start();
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(8))
                    .pollInterval(Duration.ofMillis(10))
                    .until(
                            () ->
                                    traces.count("agent.run") == 1
                                            && ((Map<?, ?>)
                                                            ReflectionTestUtils.getField(
                                                                    worker, "running"))
                                                    .isEmpty());
        }

        public void close() {
            worker.close();
            api.close();
        }
    }

    private static final class Recorded {
        final String operation, parent;
        final Map<String, String> tags = new ConcurrentHashMap<>();
        final ExecutionTelemetry.Scope scope = mock(ExecutionTelemetry.Scope.class);
        final AtomicBoolean closed = new AtomicBoolean();
        final long startedAt;
        final AtomicLong endedAt = new AtomicLong();

        Recorded(
                String operation,
                String parent,
                Map<String, String> attributes,
                long startedAt,
                int number) {
            this.operation = operation;
            this.parent = parent;
            this.startedAt = startedAt;
            tags.putAll(ExecutionTelemetry.correlation());
            tags.putAll(attributes);
            when(scope.parent())
                    .thenReturn(
                            "00-"
                                    + "1".repeat(32)
                                    + "-"
                                    + String.format("%016x", number + 10)
                                    + "-01");
            doAnswer(
                            call -> {
                                tags.put(call.getArgument(0), call.getArgument(1));
                                return null;
                            })
                    .when(scope)
                    .tag(anyString(), anyString());
            doAnswer(
                            call -> {
                                closed.set(true);
                                return null;
                            })
                    .when(scope)
                    .close();
            doAnswer(
                            call -> {
                                endedAt.set(call.getArgument(0));
                                closed.set(true);
                                return null;
                            })
                    .when(scope)
                    .closeAt(anyLong());
        }
    }

    private static final class Traces {
        final ExecutionTelemetry execution = mock(ExecutionTelemetry.class);
        final List<Recorded> spans = new CopyOnWriteArrayList<>();

        Traces() {
            when(execution.open(anyString(), anyString(), anyMap()))
                    .thenAnswer(
                            call ->
                                    record(
                                            call.getArgument(0),
                                            call.getArgument(1),
                                            call.getArgument(2),
                                            0));
            when(execution.detached(anyString(), anyString(), anyMap()))
                    .thenAnswer(
                            call ->
                                    record(
                                            call.getArgument(0),
                                            call.getArgument(1),
                                            call.getArgument(2),
                                            0));
            when(execution.detachedAt(anyString(), anyString(), anyMap(), anyLong()))
                    .thenAnswer(
                            call ->
                                    record(
                                            call.getArgument(0),
                                            call.getArgument(1),
                                            call.getArgument(2),
                                            call.getArgument(3)));
        }

        ExecutionTelemetry.Scope record(
                String operation, String parent, Map<String, String> attributes, long started) {
            var recorded = new Recorded(operation, parent, attributes, started, spans.size());
            spans.add(recorded);
            return recorded.scope;
        }

        int count(String operation) {
            return (int) spans.stream().filter(span -> span.operation.equals(operation)).count();
        }

        Recorded only(String operation) {
            var matches = spans.stream().filter(span -> span.operation.equals(operation)).toList();
            assertEquals(1, matches.size(), operation);
            return matches.getFirst();
        }
    }
}
