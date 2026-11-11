package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class ItemResultsAcceptanceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ItemResultsAcceptance handler = new ItemResultsAcceptance();

    private ExecutionContext context() {
        return new ExecutionContext(
                "run",
                "session",
                1,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                () -> {});
    }

    private ProcessorPlan plan(String config) throws Exception {
        return new ProcessorPlan(
                List.of(
                        new ProcessorPlan.Binding(
                                ProcessorPlan.Kind.RESULT,
                                "result.items",
                                "1",
                                json.readTree(config))));
    }

    private static final String CONFIG = "{\"expected_ids\":[\"first\",\"second\"]}";
    private static final String PARTIAL =
            "{\"items\":[{\"item_id\":\"second\",\"status\":\"FAILED\",\"error\":\"No source"
                + " data\"},{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{\"answer\":42}}]}";

    @Test
    void installedBeanRequiresExplicitAllowlistingAndUsesRealExecutionScope() throws Exception {
        var disabled =
                new ExecutionProcessors(List.of(handler), ExecutionProcessors.DEFAULT_ALLOWED);
        assertFalse(disabled.supports(plan(CONFIG)));
        assertThrows(IllegalArgumentException.class, () -> disabled.validate(plan(CONFIG)));
        assertTrue(
                disabled.catalog().stream().noneMatch(entry -> entry.id().equals("result.items")));
        var enabled =
                new ExecutionProcessors(
                        List.of(handler), ExecutionProcessors.DEFAULT_ALLOWED + ",result.items@1");
        assertTrue(enabled.supports(plan(CONFIG)));
        var schema =
                enabled.catalog().stream()
                        .filter(entry -> entry.id().equals("result.items"))
                        .findFirst()
                        .orElseThrow()
                        .configSchema();
        assertDoesNotThrow(() -> new BoundedJsonSchema(schema).parse(CONFIG, 8192));
        try (var scope = enabled.open(context(), plan(CONFIG))) {
            assertDoesNotThrow(() -> scope.accept(PARTIAL));
            assertThrows(ExecutionProcessors.Rejected.class, () -> scope.accept("{\"items\":[]}"));
        }
        assertNull(ExecutionProcessors.current());
    }

    @Test
    void invalidConfigurationCannotPublishHiddenPermissionsOrUnboundedLists() throws Exception {
        for (var config :
                List.of(
                        "{}",
                        "[]",
                        "{\"expected_ids\":[]}",
                        "{\"expected_ids\":[\"a\",\"a\"]}",
                        "{\"expected_ids\":[\"a/b\"]}",
                        "{\"expected_ids\":[1]}",
                        "{\"expected_ids\":[\"a\"],\"require_all_success\":1}",
                        "{\"expected_ids\":[\"a\"],\"permissions\":[\"tool:*\"]}"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> handler.validate(json.readTree(config)),
                    config);
        var tooMany = json.createObjectNode();
        var ids = tooMany.putArray("expected_ids");
        for (int i = 0; i < 129; i++) ids.add("id" + i);
        assertThrows(IllegalArgumentException.class, () -> handler.validate(tooMany));
        var tooLong = json.createObjectNode();
        tooLong.putArray("expected_ids").add("a".repeat(65));
        assertThrows(IllegalArgumentException.class, () -> handler.validate(tooLong));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new BoundedJsonSchema(handler.configSchema())
                                .parse(
                                        "{\"expected_ids\":[\"a\"],\"require_all_success\":1}",
                                        8192));
    }

    @Test
    void countUniqueIdentityStatusAndResultConsistencyAreAllRequired() throws Exception {
        var config = json.readTree("{\"expected_ids\":[\"first\"]}");
        for (var result :
                List.of(
                        "{}",
                        "{\"items\":{}}",
                        "{\"items\":[]}",
                        "{\"items\":[{}]}",
                        "{\"items\":[{\"item_id\":\"other\",\"status\":\"SUCCESS\",\"result\":{}}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"RUNNING\",\"result\":{}}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":[],\"error\":null}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{},\"error\":\"bad\"}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"FAILED\",\"result\":{},\"error\":\"bad\"}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"FAILED\",\"error\":\""
                                + " \"}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"FAILED\",\"error\":1}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{},\"unknown\":true}]}",
                        "{\"items\":[],\"items\":[{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{}}]}",
                        "{\"items\":[{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{}}]}"
                                + " {}"))
            assertThrows(
                    ExecutionProcessors.Rejected.class,
                    () -> handler.accept(context(), config, result),
                    result);
        String duplicate =
                "{\"items\":[{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{}},{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{}}]}";
        assertThrows(
                ExecutionProcessors.Rejected.class,
                () -> handler.accept(context(), json.readTree(CONFIG), duplicate));
        String error =
                json.writeValueAsString(
                        Map.of(
                                "items",
                                List.of(
                                        Map.of(
                                                "item_id",
                                                "first",
                                                "status",
                                                "FAILED",
                                                "error",
                                                "x".repeat(513)))));
        assertThrows(
                ExecutionProcessors.Rejected.class, () -> handler.accept(context(), config, error));
        assertThrows(
                ExecutionProcessors.Rejected.class,
                () -> handler.accept(context(), config, " ".repeat(256 * 1024) + "{}"));
    }

    @Test
    void allSuccessIsAnExplicitVetoAndNeverTriggersRetries() throws Exception {
        var config =
                json.readTree(
                        "{\"expected_ids\":[\"first\",\"second\"],\"require_all_success\":true}");
        assertThrows(
                ExecutionProcessors.Rejected.class,
                () -> handler.accept(context(), config, PARTIAL));
        String success =
                "{\"items\":[{\"item_id\":\"second\",\"status\":\"SUCCESS\",\"result\":{}},{\"item_id\":\"first\",\"status\":\"SUCCESS\",\"result\":{},\"error\":null}]}";
        assertDoesNotThrow(() -> handler.accept(context(), config, success));
    }

    @Test
    void publicationRejectsProvenSchemaContradictions() throws Exception {
        var config = json.readTree(CONFIG);
        for (var schema :
                List.of(
                        "{\"type\":\"object\",\"additionalProperties\":false}",
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"string\"}}}",
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":[\"string\",\"null\"]}}}",
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"minItems\":3}}}",
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"minItems\":18446744073709551616}}}",
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"maxItems\":1}}}")) {
            var contract =
                    new ProcessorPublication(
                            json.readTree(schema), Set.of(), AgentRuntime.NATIVE_DESCRIPTOR);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> handler.validatePublication(config, contract),
                    schema);
        }
        var schema =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":[\"array\",\"null\"],\"minItems\":2,\"maxItems\":2}},\"additionalProperties\":false}");
        var registry = new ExecutionProcessors(List.of(handler), "result.items@1");
        assertDoesNotThrow(
                () ->
                        registry.validatePublication(
                                plan(CONFIG),
                                new ProcessorPublication(
                                        schema, Set.of(), AgentRuntime.NATIVE_DESCRIPTOR)));
        assertDoesNotThrow(() -> new BoundedJsonSchema(schema).parse(PARTIAL, 256 * 1024));
    }

    @Test
    void sharedInstanceKeepsConcurrentInvocationsAndCancellationIsolated() throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 16; i++) {
                int index = i;
                futures.add(
                        threads.submit(
                                () -> {
                                    var config =
                                            json.valueToTree(
                                                    Map.of(
                                                            "expected_ids",
                                                            List.of("item" + index)));
                                    var value =
                                            json.writeValueAsString(
                                                    Map.of(
                                                            "items",
                                                            List.of(
                                                                    Map.of(
                                                                            "item_id",
                                                                            "item" + index,
                                                                            "status",
                                                                            "SUCCESS",
                                                                            "result",
                                                                            Map.of()))));
                                    handler.accept(context(), config, value);
                                    return null;
                                }));
            }
            for (var future : futures) future.get(5, TimeUnit.SECONDS);
        }
        var cancelled = context();
        cancelled.cancellation().cancel();
        assertThrows(
                CancellationException.class,
                () -> handler.accept(cancelled, json.readTree(CONFIG), PARTIAL));
    }

    @Test
    void itemCountDoesNotMultiplyPersistentAuthorizationChecks() throws Exception {
        var checks = new AtomicInteger();
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                        checks::incrementAndGet);
        var config = json.createObjectNode();
        var ids = config.putArray("expected_ids");
        var result = json.createObjectNode();
        var items = result.putArray("items");
        for (int i = 0; i < 128; i++) {
            ids.add("item" + i);
            var item = items.addObject();
            item.put("item_id", "item" + i).put("status", "SUCCESS");
            item.putObject("result");
        }
        handler.accept(context, config, result.toString());
        assertEquals(
                1,
                checks.get(),
                "the processor fences once, then checks cheap cancellation/deadline between bounded"
                        + " items");
    }
}
