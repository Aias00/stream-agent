package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

class ExecutionProcessorsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutionProcessors registry =
            new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);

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

    private ProcessorPlan plan(ProcessorPlan.Kind kind, String id, String config) throws Exception {
        return new ProcessorPlan(
                List.of(new ProcessorPlan.Binding(kind, id, "1", json.readTree(config))));
    }

    @Test
    void configurationIsImmutableCanonicalAndOrderSensitive() throws Exception {
        var config = json.readTree("{\"text\":\"reference\",\"other\":{\"b\":2,\"a\":1}}");
        var binding = new ProcessorPlan.Binding(ProcessorPlan.Kind.CONTEXT, "fixture", "1", config);
        var first = new ProcessorPlan(List.of(binding));
        String hash = first.fingerprint();
        ((com.fasterxml.jackson.databind.node.ObjectNode) config).put("text", "changed");
        ((com.fasterxml.jackson.databind.node.ObjectNode) binding.config())
                .put("text", "another change");
        assertEquals(hash, first.fingerprint());
        var reordered =
                new ProcessorPlan.Binding(
                        ProcessorPlan.Kind.CONTEXT,
                        "fixture",
                        "1",
                        json.readTree("{\"other\":{\"a\":1,\"b\":2},\"text\":\"reference\"}"));
        assertEquals(hash, new ProcessorPlan(List.of(reordered)).fingerprint());
        var other =
                new ProcessorPlan.Binding(
                        ProcessorPlan.Kind.RESULT, "fixture.result", "1", json.createObjectNode());
        assertNotEquals(
                new ProcessorPlan(List.of(binding, other)).fingerprint(),
                new ProcessorPlan(List.of(other, binding)).fingerprint());
        assertFalse(first.provenance().toString().contains("reference"));
    }

    @Test
    void rejectsUnavailableVersionWrongKindUnknownOptionsAndDuplicateBindings() throws Exception {
        var available =
                plan(ProcessorPlan.Kind.CONTEXT, "context.static", "{\"text\":\"reference\"}");
        registry.validate(available);
        assertTrue(registry.supports(available));
        var absent =
                new ProcessorPlan(
                        List.of(
                                new ProcessorPlan.Binding(
                                        ProcessorPlan.Kind.CONTEXT,
                                        "context.static",
                                        "2",
                                        json.readTree("{\"text\":\"reference\"}"))));
        assertFalse(registry.supports(absent));
        assertThrows(IllegalArgumentException.class, () -> registry.validate(absent));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        registry.validate(
                                plan(
                                        ProcessorPlan.Kind.MODEL,
                                        "context.static",
                                        "{\"text\":\"reference\"}")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        registry.validate(
                                plan(
                                        ProcessorPlan.Kind.CONTEXT,
                                        "context.static",
                                        "{\"text\":\"reference\",\"url\":\"https://example.invalid\"}")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ProcessorPlan(
                                List.of(
                                        available.bindings().getFirst(),
                                        available.bindings().getFirst())));
        assertFalse(new ExecutionProcessors(List.of(), "").supports(available));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExecutionProcessors(List.of(), "uninstalled@1"));
    }

    @Test
    void typedContributionsFollowDeclaredOrderAndScopeAlwaysClears() throws Exception {
        var calls = new ArrayList<String>();
        class Contributor implements LifecycleProcessor.ContextContributor {
            private final String id;

            Contributor(String id) {
                this.id = id;
            }

            public Descriptor descriptor() {
                return new Descriptor(id, "1", ProcessorPlan.Kind.CONTEXT);
            }

            public void validate(JsonNode config) {}

            public List<String> contribute(ExecutionContext context, JsonNode config) {
                calls.add(id);
                return List.of(id);
            }
        }
        var custom =
                new ExecutionProcessors(
                        List.of(new Contributor("fixture.a"), new Contributor("fixture.b")),
                        "fixture.a@1,fixture.b@1");
        var ordered =
                new ProcessorPlan(
                        List.of(
                                new ProcessorPlan.Binding(
                                        ProcessorPlan.Kind.CONTEXT,
                                        "fixture.b",
                                        "1",
                                        json.createObjectNode()),
                                new ProcessorPlan.Binding(
                                        ProcessorPlan.Kind.CONTEXT,
                                        "fixture.a",
                                        "1",
                                        json.createObjectNode())));
        try (var scope = custom.open(context(), ordered)) {
            assertSame(scope, ExecutionProcessors.current());
            assertEquals(
                    List.of("fixture.b", "fixture.a"),
                    scope.contribute().stream()
                            .map(ExecutionProcessors.Contribution::processor)
                            .toList());
            assertEquals(List.of("fixture.b", "fixture.a"), calls);
            assertThrows(IllegalStateException.class, () -> custom.open(context(), ordered));
        }
        assertNull(ExecutionProcessors.current());
    }

    @Test
    void outputLimitKeepsDemandAndCancellationWithoutCollectingWholeResponse() throws Exception {
        var requested = new AtomicInteger();
        var cancelled = new AtomicInteger();
        var source =
                Flux.just(
                                new Models.ChatChunk("ab", List.of()),
                                new Models.ChatChunk("cd", List.of()),
                                new Models.ChatChunk("ef", List.of()))
                        .doOnNext(c -> requested.incrementAndGet())
                        .doOnCancel(cancelled::incrementAndGet);
        try (var scope =
                registry.open(
                        context(),
                        plan(
                                ProcessorPlan.Kind.MODEL,
                                "model.output-limit",
                                "{\"max_characters\":3}"))) {
            StepVerifier.create(scope.model(source), 0)
                    .then(() -> assertEquals(0, requested.get()))
                    .thenRequest(1)
                    .expectNextMatches(c -> c.content().equals("ab"))
                    .then(() -> assertEquals(1, requested.get()))
                    .thenRequest(1)
                    .expectErrorMatches(
                            e ->
                                    e instanceof ExecutionProcessors.Rejected
                                            && e.getMessage()
                                                    .equals("processor_model_output_limit"))
                    .verify();
            assertEquals(2, requested.get());
            assertTrue(cancelled.get() > 0);
        }
    }

    @Test
    void wrapperCannotResubscribeTheUnderlyingRequestOrReenterNext() throws Exception {
        var subscriptions = new AtomicInteger();
        var source =
                Flux.defer(
                        () -> {
                            subscriptions.incrementAndGet();
                            return Flux.just(new Models.ChatChunk("one", List.of()));
                        });
        LifecycleProcessor.ModelWrapper replay =
                new LifecycleProcessor.ModelWrapper() {
                    public Descriptor descriptor() {
                        return new Descriptor("fixture.replay", "1", ProcessorPlan.Kind.MODEL);
                    }

                    public void validate(JsonNode config) {}

                    public Flux<Models.ChatChunk> wrap(
                            ExecutionContext context,
                            JsonNode config,
                            Supplier<Flux<Models.ChatChunk>> next) {
                        var stream = next.get();
                        return Flux.concat(stream, stream);
                    }
                };
        var custom = new ExecutionProcessors(List.of(replay), "fixture.replay@1");
        try (var scope =
                custom.open(context(), plan(ProcessorPlan.Kind.MODEL, "fixture.replay", "{}"))) {
            StepVerifier.create(scope.model(source))
                    .expectNextCount(1)
                    .expectError(ExecutionProcessors.Rejected.class)
                    .verify();
            assertEquals(1, subscriptions.get());
        }
        LifecycleProcessor.ModelWrapper twice =
                new LifecycleProcessor.ModelWrapper() {
                    public Descriptor descriptor() {
                        return new Descriptor("fixture.twice", "1", ProcessorPlan.Kind.MODEL);
                    }

                    public void validate(JsonNode config) {}

                    public Flux<Models.ChatChunk> wrap(
                            ExecutionContext context,
                            JsonNode config,
                            Supplier<Flux<Models.ChatChunk>> next) {
                        next.get();
                        return next.get();
                    }
                };
        var invalid = new ExecutionProcessors(List.of(twice), "fixture.twice@1");
        try (var scope =
                invalid.open(context(), plan(ProcessorPlan.Kind.MODEL, "fixture.twice", "{}"))) {
            assertThrows(ExecutionProcessors.Rejected.class, () -> scope.model(source));
        }
    }

    @Test
    void toolAndResultPoliciesCanOnlyVetoAndDoNotTreatMalformedJsonAsSuccess() throws Exception {
        var bindings =
                new ArrayList<>(
                        plan(
                                        ProcessorPlan.Kind.TOOL_POLICY,
                                        "tool.deny",
                                        "{\"tools\":[\"sandbox_execute\"]}")
                                .bindings());
        bindings.addAll(
                plan(
                                ProcessorPlan.Kind.RESULT,
                                "result.required-fields",
                                "{\"fields\":[\"answer\"]}")
                        .bindings());
        try (var scope = registry.open(context(), new ProcessorPlan(bindings))) {
            scope.beforeTool("math_calculate", false);
            assertThrows(
                    ExecutionProcessors.Rejected.class,
                    () -> scope.beforeTool("sandbox_execute", true));
            scope.accept("{\"answer\":42}");
            for (var invalid :
                    List.of(
                            "{}",
                            "{\"answer\":null}",
                            "[]",
                            "{\"answer\":42} {\"answer\":43}",
                            "{\"answer\":null,\"answer\":42}",
                            "not JSON"))
                assertThrows(ExecutionProcessors.Rejected.class, () -> scope.accept(invalid));
        }
    }

    @Test
    void closedScopeRejectsLateSubscriptionsAndCancelsInFlightIo() {
        var subscribed = new AtomicInteger();
        var cancelled = new AtomicInteger();
        var scope = registry.open(context(), null);
        var late =
                scope.model(
                        Flux.defer(
                                () -> {
                                    subscribed.incrementAndGet();
                                    return Flux.never();
                                }));
        scope.close();
        StepVerifier.create(late).expectError(ExecutionProcessors.Rejected.class).verify();
        assertEquals(0, subscribed.get());
        var active = registry.open(context(), null);
        StepVerifier.create(
                        active.model(
                                Flux.<Models.ChatChunk>never()
                                        .doOnSubscribe(s -> subscribed.incrementAndGet())
                                        .doOnCancel(cancelled::incrementAndGet)))
                .then(active::close)
                .expectError(ExecutionProcessors.Rejected.class)
                .verify();
        assertEquals(1, subscribed.get());
        assertEquals(1, cancelled.get());
        assertNull(ExecutionProcessors.current());
    }

    @Test
    void cancellationAndDeadlineStopProcessorCallsAndModelIo() throws Exception {
        var context = context();
        var subscriptions = new AtomicInteger();
        try (var scope = registry.open(context, null)) {
            var stream =
                    scope.model(
                            Flux.defer(
                                    () -> {
                                        subscriptions.incrementAndGet();
                                        return Flux.never();
                                    }));
            context.cancellation().cancel();
            assertThrows(CancellationException.class, scope::contribute);
            StepVerifier.create(stream).expectError(CancellationException.class).verify();
            assertEquals(0, subscriptions.get());
        }
        var expired =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() - 1,
                        () -> fail("expired context must not touch persistence"));
        assertThrows(CancellationException.class, () -> registry.open(expired, null));
        assertNull(ExecutionProcessors.current());
    }
}
