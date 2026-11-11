package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.accounting.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.model.ModelBudget;

import java.nio.file.*;
import java.util.*;

class TaskAccountingTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static String policy(String version, String input) {
        return "{\"version\":\""
                + version
                + "\",\"currency\":\"USD\",\"models\":[{\"route\":\"default\",\"model\":\"fixture\",\"kind\":\"chat\",\"input_per_million\":\""
                + input
                + "\",\"output_per_million\":\"2\",\"cache_read_per_million\":\"0.1\",\"cache_write_per_million\":\"2\"}],\"tools\":[{\"name\":\"lookup\",\"per_attempt\":\"0.01\"}]}";
    }

    @Test
    void frozenPricesIncludeCacheAndEveryToolRetryWithoutDoubleCounting() throws Exception {
        Path file = Files.createTempFile("cost-policy-", ".json");
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            Files.writeString(file, policy("v1", "1"));
            var prices = new CostPolicy(f.base.db, file.toString());
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "priced", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            var settings = new ModelSettings();
            settings.setChatModel("fixture");
            var budgets = new ModelBudget(f.base.db, f.base.store, settings);
            org.springframework.test.util.ReflectionTestUtils.setField(budgets, "costs", prices);
            try (var scope = budgets.open(run)) {
                var first = ModelBudget.reserve(10, 20, "chat");
                first.usage(
                        JSON.readTree(
                                "{\"prompt_tokens\":100,\"completion_tokens\":20,\"prompt_tokens_details\":{\"cached_tokens\":40},\"cache_write_input_tokens\":10}"));
                var second = ModelBudget.reserve(10, 20, "chat");
                second.usage(
                        JSON.readTree(
                                "{\"prompt_tokens\":10,\"completion_tokens\":5,\"prompt_tokens_details\":{\"cached_tokens\":0},\"cache_write_input_tokens\":0}"));
                scope.finish();
            }
            var tools = new ToolLedger(f.base.db, f.base.store);
            org.springframework.test.util.ReflectionTestUtils.setField(tools, "costs", prices);
            var call = tools.start(run, 1, "provider", "lookup", "{}", "hash");
            tools.attempt(run, call.id(), 1);
            tools.attempt(run, call.id(), 2);
            tools.finish(run, call.id(), "COMPLETED", "{}", "");
            assertTrue(tools.start(run, 1, "provider", "lookup", "{}", "hash").cached());
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            var usage = f.tasks.taskUsage(caller, task, 1);
            var cost = (Map<?, ?>) usage.get("cost");
            assertEquals(135L, usage.get("total_tokens"));
            assertEquals(true, cost.get("complete"));
            assertEquals("ESTIMATED", cost.get("quality"));
            assertEquals("0.020134", cost.get("total_amount"));
            assertEquals(2L, cost.get("tool_attempts"));
            assertEquals(40L, cost.get("cached_input_tokens"));
            Files.writeString(file, policy("v1", "9"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new CostPolicy(f.base.db, file.toString()));
            Files.writeString(file, policy("v2", "9"));
            new CostPolicy(f.base.db, file.toString());
            assertEquals(
                    "0.020134", TaskAccounting.summary(f.base.db, id, true).get("total_amount"));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    void failedOrMissingUsageAndHistoricalPricesRemainUnknown() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "unknown-cost", f.request()).get("id");
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(id, "worker", 60000);
            try (var scope =
                    new ModelBudget(f.base.db, f.base.store, new ModelSettings()).open(run)) {
                ModelBudget.reserve(1, 1, "chat");
                var second = ModelBudget.reserve(1, 1, "chat");
                second.usage(JSON.readTree("{\"prompt_tokens\":8,\"completion_tokens\":2}"));
                scope.finish();
            }
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            var usage = f.tasks.taskUsage(caller, task, 1);
            var cost = (Map<?, ?>) usage.get("cost");
            assertEquals(2L, usage.get("model_calls"));
            assertEquals(false, usage.get("complete"));
            assertEquals(false, cost.get("complete"));
            assertEquals(2L, cost.get("unpriced_model_calls"));
            assertNull(cost.get("total_amount"));
            assertNull(cost.get("cached_input_tokens"));
            var timing = (Map<?, ?>) usage.get("timing");
            assertTrue((long) timing.get("server_total_ms") >= 0);
            assertNull(timing.get("client_ttft_ms"));
        }
    }
}
