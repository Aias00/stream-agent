package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.RetrievalEvaluation;
import org.streamagent.domain.context.Retriever;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.ToolEngine;

import java.util.*;
import java.util.stream.Stream;

class ExecutionControlsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @Test
    void rejectsOversizedModelInputBeforeNetwork() {
        var settings = new ModelSettings();
        settings.setChatModel("fixture");
        settings.setBaseUrl("http://127.0.0.1:1");
        settings.setMaxInputTokens(64);
        var models = new CompatibleModels(settings, new ObjectMapper());
        var messages = List.of(new Models.Message("user", "large".repeat(100)));
        assertThrows(ModelBudget.Exceeded.class, () -> models.chat(messages));
        assertThrows(ModelBudget.Exceeded.class, () -> models.chat(messages, List.of()));
    }

    @Test
    void retriesOnlyExplicitTransientReadFailures() {
        assertTrue(ToolEngine.retryable(false, new java.io.IOException(), 1, 2));
        assertTrue(ToolEngine.retryable(false, new ToolFailure("sandbox_busy", false), 2, 2));
        assertFalse(ToolEngine.retryable(false, new java.io.IOException(), 3, 2));
        assertFalse(ToolEngine.retryable(true, new java.io.IOException(), 1, 2));
        assertFalse(
                ToolEngine.retryable(false, new ToolFailure("upstream_unavailable", true), 1, 2));
        assertFalse(ToolEngine.retryable(false, new IllegalArgumentException(), 1, 2));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void reservationsSurviveReopenAndUnknownUsageIsNotZero(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store.accept(binding, DurableStoreTest.command(1, "budget")).runId(),
                            "worker",
                            10000);
            var settings = new ModelSettings();
            settings.setMaxRunTokens(3000);
            var budgets = new ModelBudget(f.db, f.store, settings);
            try (var scope = budgets.open(run)) {
                var ticket = ModelBudget.reserve(500, 1000, "plan");
                ticket.usage(
                        new ObjectMapper()
                                .readTree("{\"prompt_tokens\":120,\"completion_tokens\":30}"));
                ModelBudget.reserve(500, 1000, "chat");
                assertThrows(IllegalStateException.class, () -> ModelBudget.reserve(1, 1, "plan"));
            }
            assertEquals(
                    3000,
                    f.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run.id()));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE actual_input_tokens IS"
                                    + " NULL",
                            Integer.class));
            assertEquals(
                    120,
                    f.db.queryForObject(
                            "SELECT SUM(actual_input_tokens) FROM agent_model_usage",
                            Integer.class));
            try (var scope = new ModelBudget(f.db, f.store, settings).open(run)) {
                assertThrows(IllegalStateException.class, () -> ModelBudget.reserve(1, 1, "chat"));
            }
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            f.store.recoverExpired();
            try (var scope = budgets.open(run)) {
                assertThrows(
                        java.util.concurrent.CancellationException.class,
                        () -> ModelBudget.reserve(1, 1, "chat"));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void curatedRetrievalQualityAndStrictFiltering(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            String session = DurableStoreTest.bind(f.store).sessionId();
            var knowledge = new KnowledgeService(f.db, f.store, new ObjectMapper());
            String redis =
                    (String)
                            knowledge
                                    .ingest(
                                            session,
                                            "Redis",
                                            "",
                                            "Redis Streams reconnect cursor replay 消息 重连 恢复")
                                    .get("document_id");
            String java =
                    (String)
                            knowledge
                                    .ingest(
                                            session,
                                            "Java",
                                            "",
                                            "Java virtual threads scheduling lightweight blocking")
                                    .get("document_id");
            knowledge.ingest(session, "unrelated", "", "Redis cookbook vegetables recipes");
            for (var example :
                    Map.of(
                                    "Streams reconnect cursor",
                                    redis,
                                    "virtual threads scheduling",
                                    java,
                                    "消息 重连 恢复",
                                    redis)
                            .entrySet()) {
                var score =
                        RetrievalEvaluation.score(
                                knowledge.retrieve(session, example.getKey(), 4, 4000),
                                Set.of(example.getValue()),
                                1);
                assertEquals(1, score.precisionAtK());
                assertEquals(1, score.recallAtK());
                assertEquals(1, score.reciprocalRank());
            }
            ReflectionTestUtils.setField(knowledge, "minCoverage", 1.0);
            assertTrue(knowledge.retrieve(session, "Redis unknownterm", 4, 4000).isEmpty());
            ReflectionTestUtils.setField(knowledge, "minCoverage", 0.0);
            ReflectionTestUtils.setField(knowledge, "minScore", Double.MAX_VALUE);
            assertTrue(knowledge.retrieve(session, "Redis", 4, 4000).isEmpty());
            ReflectionTestUtils.setField(knowledge, "minScore", 0.0);
            ReflectionTestUtils.setField(knowledge, "relativeScore", 1.0);
            var best = knowledge.retrieve(session, "Redis", 10, 8000);
            assertFalse(best.isEmpty());
            assertTrue(best.stream().allMatch(h -> h.score() == best.getFirst().score()));
            knowledge.ingest(session, "many chunks", "", "Redis ".repeat(400));
            ReflectionTestUtils.setField(knowledge, "relativeScore", 0.0);
            ReflectionTestUtils.setField(knowledge, "maxPerDocument", 1);
            var diversified = knowledge.retrieve(session, "Redis", 10, 8000);
            assertEquals(
                    diversified.size(),
                    diversified.stream().map(Retriever.Hit::document_id).distinct().count());
            var scored =
                    RetrievalEvaluation.score(
                            List.of(
                                    new Retriever.Hit("a", "wrong", "", "", 1, ""),
                                    new Retriever.Hit("b", redis, "", "", 0.5, "")),
                            Set.of(redis),
                            2);
            assertEquals(0.5, scored.precisionAtK());
            assertEquals(1, scored.recallAtK());
            assertEquals(0.5, scored.reciprocalRank());
        }
    }
}
