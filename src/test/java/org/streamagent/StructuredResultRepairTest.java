package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.worker.execution.StructuredResultRepair;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class StructuredResultRepairTest {
    static final class Model implements Models {
        final AtomicInteger calls = new AtomicInteger();
        boolean fail, stall;
        String answer = "{\"answer\":\"ok\"}";

        public Flux<String> chat(List<Message> messages) {
            throw new AssertionError("must explicitly disable tools");
        }

        public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
            assertTrue(tools.isEmpty());
            assertEquals(2, messages.size());
            assertTrue(messages.getFirst().content().startsWith("Repair only"));
            calls.incrementAndGet();
            if (stall) return Flux.never();
            if (fail) return Flux.error(new IllegalStateException("fixture provider error"));
            return Flux.just(new ChatChunk(answer, List.of()));
        }

        public String mode() {
            return "repair-fixture";
        }

        public Mono<String> transcribe(byte[] bytes) {
            throw new AssertionError("no ASR");
        }

        public Flux<byte[]> synthesize(String text) {
            throw new AssertionError("no TTS");
        }
    }

    @Test
    void changedFactsGetBoundedFeedbackWithoutReplacingOriginalOrCallingTools() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "feedback", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var calls = new AtomicInteger();
            var model = mock(Models.class);
            when(model.chat(anyList(), anyList()))
                    .thenAnswer(
                            invocation -> {
                                List<Models.Message> messages = invocation.getArgument(0);
                                assertTrue(((List<?>) invocation.getArgument(1)).isEmpty());
                                var payload =
                                        ApiPlatformTest.JSON.readTree(messages.get(1).content());
                                assertEquals("{\"answer\":7}", payload.path("candidate").asText());
                                if (calls.incrementAndGet() == 2)
                                    assertEquals(
                                            "RESULT_REPAIR_FACTS_CHANGED",
                                            payload.path("previous_attempt_error").asText());
                                return Flux.just(
                                        new Models.ChatChunk(
                                                "{\"answer\":\"changed\"}", List.of()));
                            });
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            2,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            assertEquals(
                    "{\"answer\":7}",
                    repair.repair(
                            run,
                            context,
                            f.access.published(run.sessionId()),
                            "{\"answer\":7}",
                            budget));
            assertEquals(2, calls.get());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_result_repair WHERE"
                                    + " error_code='RESULT_REPAIR_FACTS_CHANGED'",
                            Integer.class));
            assertEquals(
                    "{\"answer\":7}",
                    f.base.db.queryForObject(
                            "SELECT candidate_text FROM agent_result_original", String.class));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "other"})
    void publishedResultsRepairWithoutApplicationEnrollment(String legacyClients) throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "automatic", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            legacyClients,
                            2,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            assertEquals(
                    "{\"answer\":\"ok\"}",
                    repair.repair(
                            run,
                            context,
                            f.access.published(run.sessionId()),
                            "```json\n{answer:'ok',}\n```",
                            null));
            assertEquals(0, model.calls.get());
            assertEquals(
                    "VALIDATED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_result_repair", String.class));
            assertEquals("ordinary text", repair.repair(run, context, null, "ordinary text", null));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_result_repair", Integer.class));
        }
    }

    @Test
    void wrappedValidObjectNormalizesWithoutModelAndRetainsOriginal() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "wrapped", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            String original = "Visible explanation\n```json\n{\"answer\":\"ok\"}\n```";
            assertEquals(
                    "{\"answer\":\"ok\"}",
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, null));
            assertEquals(0, model.calls.get());
            assertEquals(
                    original,
                    f.base.db.queryForObject(
                            "SELECT candidate_text FROM agent_result_original", String.class));
        }
    }

    @Test
    void resultOnlyFinalizationUsesExistingContextOnceWithoutTools() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "finalize", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = mock(Models.class);
            when(model.chat(anyList(), anyList()))
                    .thenAnswer(
                            invocation -> {
                                List<Models.Message> messages = invocation.getArgument(0);
                                List<Models.ToolSpec> tools = invocation.getArgument(1);
                                assertTrue(tools.isEmpty());
                                assertEquals("verified evidence", messages.getFirst().content());
                                assertTrue(
                                        messages.getLast()
                                                .content()
                                                .contains("Preserve uncertainty"));
                                return Flux.just(
                                        new Models.ChatChunk("{\"answer\":\"ok\"}", List.of()));
                            });
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            var history = List.of(new Models.Message("system", "verified evidence"));
            String original = "Plain final assessment";
            assertEquals(
                    "{\"answer\":\"ok\"}",
                    repair.repair(
                            run,
                            context,
                            f.access.published(run.sessionId()),
                            original,
                            budget,
                            history));
            assertEquals(
                    "FINALIZE",
                    f.base.db.queryForObject("SELECT mode FROM agent_result_repair", String.class));
            assertEquals(
                    original,
                    repair.repair(
                            run,
                            context,
                            f.access.published(run.sessionId()),
                            original,
                            budget,
                            history));
            verify(model, times(1)).chat(anyList(), anyList());
        }
    }

    @Test
    void proseWithCodeBracesCanFinalizeFromVerifiedContext() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "finalize", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = mock(Models.class);
            when(model.chat(anyList(), anyList()))
                    .thenAnswer(
                            invocation -> {
                                List<Models.Message> messages = invocation.getArgument(0);
                                List<Models.ToolSpec> tools = invocation.getArgument(1);
                                assertTrue(tools.isEmpty());
                                assertEquals("verified evidence", messages.getFirst().content());
                                assertTrue(
                                        messages.getLast()
                                                .content()
                                                .contains("Preserve uncertainty"));
                                return Flux.just(
                                        new Models.ChatChunk("{\"answer\":\"ok\"}", List.of()));
                            });
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            var history = List.of(new Models.Message("system", "verified evidence"));
            String original =
                    "Reviewed code: `if (ready) { return; }`. No blocking defect verified.";
            assertEquals(
                    "{\"answer\":\"ok\"}",
                    repair.repair(
                            run,
                            context,
                            f.access.published(run.sessionId()),
                            original,
                            budget,
                            history));
            assertEquals(
                    "FINALIZE",
                    f.base.db.queryForObject("SELECT mode FROM agent_result_repair", String.class));
            assertEquals(
                    original,
                    repair.repair(
                            run,
                            context,
                            f.access.published(run.sessionId()),
                            original,
                            budget,
                            history));
            verify(model, times(1)).chat(anyList(), anyList());
        }
    }

    @Test
    void malformedSyntaxNormalizesWithoutModelOrRepeatingBusinessAndOriginalIsImmutable()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "repair", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            String original = "```json\n{answer:'ok',}\n```";
            String result =
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, null);
            assertEquals("{\"answer\":\"ok\"}", result);
            assertEquals(0, model.calls.get());
            assertEquals(
                    original,
                    f.base.db.queryForObject(
                            "SELECT candidate_text FROM agent_result_original", String.class));
            assertEquals(
                    "VALIDATED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_result_repair", String.class));
            f.base.store.complete(run, result);
            assertEquals("COMPLETED", f.tasks.view(caller, task).get("status"));
            assertNotNull(f.tasks.view(caller, task).get("result_repair"));
        }
    }

    @Test
    void modelRepairCannotChangeFactsOrInventRequiredFieldsAndNeverGetsTools() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "guard", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            model.answer = "{\"answer\":\"CHANGED_FACT\"}";
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> assertTrue(f.base.store.active(run)));
            String original = "{\"answer\":7}";
            assertEquals(
                    original,
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, budget));
            assertEquals(1, model.calls.get());
            assertEquals(
                    "INVALID",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_result_repair", String.class));
            assertEquals(
                    original,
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, budget));
            assertEquals(1, model.calls.get(), "Retries cannot repeat an accepted repair attempt");
            f.base.store.complete(run, original);
            assertEquals("FAILED", f.tasks.view(caller, task).get("status"));
        }
    }

    @Test
    void modelFailurePreservesOriginalAndMarksRepairTraceAsFailed() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "error", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            model.fail = true;
            var telemetry = mock(ExecutionTelemetry.class);
            var span = mock(ExecutionTelemetry.Scope.class);
            when(telemetry.detached(anyString(), anyString(), anyMap())).thenReturn(span);
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            telemetry,
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> {});
            String original = "{\"answer\":7}";
            assertEquals(
                    original,
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, budget));
            assertEquals(
                    "FAILED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_result_repair", String.class));
            verify(span).error(eq("result_repair_failed"), any(Throwable.class));
            verify(span).close();
            verify(telemetry, times(1)).event("agent.result.repair.attempt", "failed");
            verify(telemetry, never()).event("agent.result.repair", "failed");
        }
    }

    @Test
    void deterministicProjectionDropsOnlyForbiddenFieldsWithoutCallingModel() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "project", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> {});
            String original = "{\"answer\":\"ok\",\"extra\":true}";
            assertEquals(
                    "{\"answer\":\"ok\"}",
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, null));
            assertEquals(0, model.calls.get());
            assertEquals(
                    original,
                    f.base.db.queryForObject(
                            "SELECT candidate_text FROM agent_result_original", String.class));
        }
    }

    @Test
    void stalledRepairHasSpecificTimeoutAuditAndNoContentProgress() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "timeout", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            model.stall = true;
            var telemetry = mock(ExecutionTelemetry.class);
            var span = mock(ExecutionTelemetry.Scope.class);
            when(telemetry.detached(anyString(), anyString(), anyMap())).thenReturn(span);
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            telemetry,
                            "alpha",
                            1,
                            1);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + 30_000_000_000L,
                            () -> {});
            String original = "{\"answer\":7}";
            assertEquals(
                    original,
                    repair.repair(
                            run, context, f.access.published(run.sessionId()), original, budget));
            assertEquals(
                    "RESULT_REPAIR_TIMEOUT",
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_result_repair", String.class));
            verify(span).error(eq("result_repair_timeout"), any(Throwable.class));
            verify(span).tag("repair.content_received", "false");
            verify(span).tag("repair.first_content_ms", "-1");
            verify(span).close();
        }
    }

    @Test
    void missingFactsCancellationAndNonOptedInClientsDoNotCreateSuccessfulRepairs()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "missing", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var model = new Model();
            var budget = mock(ModelBudget.Scope.class);
            when(budget.turn()).thenReturn(mock(ModelBudget.Scope.Turn.class));
            var cancellation = new ExecutionCancellation();
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            cancellation,
                            System.nanoTime() + 30_000_000_000L,
                            () -> {});
            var disabled =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "other",
                            0,
                            30);
            assertEquals(
                    "{}",
                    disabled.repair(
                            run, context, f.access.published(run.sessionId()), "{}", budget));
            assertEquals(0, model.calls.get());
            var repair =
                    new StructuredResultRepair(
                            f.base.db,
                            f.base.store,
                            model,
                            ApiPlatformTest.JSON,
                            mock(ExecutionTelemetry.class),
                            "alpha",
                            1,
                            30);
            assertEquals(
                    "{}",
                    repair.repair(run, context, f.access.published(run.sessionId()), "{}", budget));
            assertEquals(
                    "INVALID",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_result_repair", String.class));
            assertEquals(0, model.calls.get(), "Missing facts must not start a futile model call");
            cancellation.cancel();
            assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () ->
                            repair.repair(
                                    run,
                                    context,
                                    f.access.published(run.sessionId()),
                                    "{}",
                                    budget));
        }
    }
}
