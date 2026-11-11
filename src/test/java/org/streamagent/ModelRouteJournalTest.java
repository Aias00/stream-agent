package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.persistence.*;

import java.util.*;
import java.util.stream.Stream;

class ModelRouteJournalTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> calls(Map<String, Object> projection) {
        return (List<Map<String, Object>>) projection.get("calls");
    }

    @ParameterizedTest
    @MethodSource("databases")
    void retainsExactSelectionAndTerminalEvidenceWithoutUsageAndRejectsForeignSession(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var accepted = f.store.accept(binding, DurableStoreTest.command(1, "private prompt"));
            var run = f.store.claim(accepted.runId(), "worker", 60000);
            var journal = new ModelRouteJournal(f.db, f.store);
            String call = UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at)"
                        + " VALUES(?,?,?,?,?,?,?,?)",
                    call,
                    run.id(),
                    run.sessionId(),
                    run.epoch(),
                    "chat",
                    1,
                    2,
                    f.store.now());
            journal.admitted(
                    call,
                    run,
                    "reviewer",
                    "free-route",
                    "compatible-gateway",
                    "free",
                    "openai-chat");
            var selected = calls(journal.read(run.sessionId(), run.id())).getFirst();
            assertEquals("DISPATCHED", selected.get("state"));
            assertEquals("free-route", selected.get("route_id"));
            assertEquals("free", selected.get("model_name"));
            assertFalse(selected.toString().contains("private prompt"));
            assertThrows(
                    DurableStore.ProtocolException.class, () -> journal.read("other", run.id()));
            // Old-epoch and expired-worker records must never animate as active calls.
            f.db.update(
                    "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE run_id=?",
                    run.id());
            assertEquals(
                    "UNKNOWN",
                    calls(journal.read(run.sessionId(), run.id())).getFirst().get("state"));
            journal.finished(call, "COMPLETED", 10, 20);
            journal.finished(call, "CANCELLED", 0, 30);
            var done = calls(journal.read(run.sessionId(), run.id())).getFirst();
            assertEquals("COMPLETED", done.get("state"));
            assertEquals(20L, ((Number) done.get("finished_at")).longValue());
            assertNull(
                    f.db.queryForObject(
                            "SELECT actual_output_tokens FROM agent_model_usage WHERE call_id=?",
                            Long.class,
                            call));
            f.db.update("DELETE FROM agent_model_usage WHERE call_id=?", call);
            assertEquals(0L, journal.read(run.sessionId(), run.id()).get("total"));
        }
    }

    @org.junit.jupiter.api.Test
    void actualSseCompletionAndFailurePersistOnWorkerWithoutProviderUsage() throws Exception {
        for (boolean success : List.of(true, false))
            try (var f = new DurableStoreTest.Fixture("h2");
                    var upstream =
                            new CompatibleSseBudgetTest.Upstream(
                                    reactor.core.publisher.Flux.just(
                                            CompatibleSseBudgetTest.bytes(
                                                    success
                                                            ? "data:"
                                                                  + " {\"choices\":[{\"delta\":{\"content\":\"hello\"},\"finish_reason\":\"stop\"}]}\n\n"
                                                                  + "data: [DONE]\n\n"
                                                            : "data:"
                                                                  + " {\"error\":{\"message\":\"fixture"
                                                                  + " error\"}}\n\n")))) {
                var binding = DurableStoreTest.bind(f.store);
                var accepted = f.store.accept(binding, DurableStoreTest.command(1, "fixture"));
                var run = f.store.claim(accepted.runId(), "worker", 60000);
                var settings = upstream.settings(262144);
                var budget = new org.streamagent.worker.model.ModelBudget(f.db, f.store, settings);
                var journal = new ModelRouteJournal(f.db, f.store);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        budget, "routes", journal);
                try (var scope = budget.open(run)) {
                    var stream =
                            new org.streamagent.worker.model.CompatibleModels(
                                            settings,
                                            new com.fasterxml.jackson.databind.ObjectMapper())
                                    .chat(CompatibleSseBudgetTest.MESSAGES);
                    assertEquals(
                            "DISPATCHED",
                            calls(journal.read(run.sessionId(), run.id())).getFirst().get("state"));
                    if (success)
                        assertEquals(
                                List.of("hello"),
                                stream.collectList().block(java.time.Duration.ofSeconds(4)));
                    else
                        assertThrows(
                                RuntimeException.class,
                                () -> stream.collectList().block(java.time.Duration.ofSeconds(4)));
                    scope.releaseTurn();
                    assertEquals(
                            success ? "COMPLETED" : "FAILED",
                            calls(journal.read(run.sessionId(), run.id())).getFirst().get("state"));
                }
            }
    }

    @org.junit.jupiter.api.Test
    void cancellationStopsThePathAndEvidenceFailureDoesNotFailTheAnswer() throws Exception {
        for (boolean brokenJournal : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture("h2");
                    var upstream =
                            new CompatibleSseBudgetTest.Upstream(
                                    reactor.core.publisher.Flux.concat(
                                            reactor.core.publisher.Flux.just(
                                                    CompatibleSseBudgetTest.bytes(
                                                            "data:"
                                                                + " {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n")),
                                            reactor.core.publisher.Flux.never()))) {
                var binding = DurableStoreTest.bind(f.store);
                var accepted = f.store.accept(binding, DurableStoreTest.command(1, "fixture"));
                var run = f.store.claim(accepted.runId(), "worker", 60000);
                var settings = upstream.settings(262144);
                var budget = new org.streamagent.worker.model.ModelBudget(f.db, f.store, settings);
                var journal = org.mockito.Mockito.spy(new ModelRouteJournal(f.db, f.store));
                if (brokenJournal)
                    org.mockito.Mockito.doThrow(
                                    new IllegalStateException("fixture persistence failure"))
                            .when(journal)
                            .finished(
                                    org.mockito.ArgumentMatchers.anyString(),
                                    org.mockito.ArgumentMatchers.anyString(),
                                    org.mockito.ArgumentMatchers.anyLong(),
                                    org.mockito.ArgumentMatchers.anyLong());
                org.springframework.test.util.ReflectionTestUtils.setField(
                        budget, "routes", journal);
                try (var scope = budget.open(run)) {
                    assertEquals(
                            "hello",
                            new org.streamagent.worker.model.CompatibleModels(
                                            settings,
                                            new com.fasterxml.jackson.databind.ObjectMapper())
                                    .chat(CompatibleSseBudgetTest.MESSAGES)
                                    .take(1)
                                    .blockLast(java.time.Duration.ofSeconds(4)));
                    scope.releaseTurn();
                    assertEquals(
                            brokenJournal ? "DISPATCHED" : "CANCELLED",
                            calls(journal.read(run.sessionId(), run.id())).getFirst().get("state"));
                }
            }
    }
}
