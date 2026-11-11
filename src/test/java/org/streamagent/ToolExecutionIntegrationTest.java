package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:tools-integration;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=true",
            "agent.tools.allowed=math_calculate,write_fixture,retry_fixture,permanent_fixture,bad_result_fixture,timeout_fixture",
            "agent.tools.timeouts.timeout_fixture.timeout-ms=10",
            "agent.tools.max-calls=3",
            "agent.tools.max-rounds=3"
        })
@Import(ToolExecutionIntegrationTest.Planning.class)
class ToolExecutionIntegrationTest {
    @TestConfiguration
    static class Planning {
        @Bean
        @Primary
        Models planner() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    String query =
                            messages.stream()
                                    .filter(m -> m.role().equals("user"))
                                    .reduce((a, b) -> b)
                                    .orElseThrow()
                                    .content();
                    long count = messages.stream().filter(m -> m.role().equals("tool")).count();
                    if (count > 0 && query.startsWith("model-")) {
                        int turn = modelTurns.incrementAndGet();
                        var failure =
                                new org.streamagent.domain.model.ModelFailure(
                                        org.streamagent.domain.model.ModelFailure.Kind
                                                .MODEL_UPSTREAM_ERROR);
                        if (query.equals("model-partial"))
                            return Flux.concat(
                                    Flux.just(new ChatChunk("visible partial", List.of())),
                                    Flux.error(failure));
                        if (query.equals("model-always")
                                || query.equals("model-transient") && turn == 1)
                            return Flux.error(failure);
                    }
                    if (count > 0 && !query.equals("loop"))
                        return chat(messages).map(text -> new ChatChunk(text, List.of()));
                    String name =
                            query.equals("timeout")
                                    ? "timeout_fixture"
                                    : query.equals("bad-result")
                                            ? "bad_result_fixture"
                                            : query.equals("retry")
                                                    ? "retry_fixture"
                                                    : query.equals("permanent")
                                                            ? "permanent_fixture"
                                                            : query.equals("write")
                                                                    ? "write_fixture"
                                                                    : query.equals("denied")
                                                                            ? "memory_put"
                                                                            : "math_calculate";
                    String arguments =
                            Set.of("write", "retry", "permanent", "bad-result", "timeout")
                                            .contains(query)
                                    ? "{}"
                                    : query.equals("invalid")
                                            ? "{\"expression\":\"2\",\"expression\":\"3\"}"
                                            : "{\"expression\":\"6 * 7\"}";
                    return Flux.just(
                            new ChatChunk(
                                    "",
                                    List.of(
                                            new ToolCall(
                                                    "call_" + count,
                                                    "function",
                                                    new FunctionCall(name, arguments)))));
                }

                public Flux<String> chat(List<Message> messages) {
                    return Flux.just("final answer");
                }

                public Mono<String> transcribe(byte[] pcm) {
                    return Mono.just("text");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "test";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired ToolRegistry registry;
    @Autowired ToolLedger ledger;
    static final AtomicInteger effects = new AtomicInteger(),
            attempts = new AtomicInteger(),
            modelTurns = new AtomicInteger();

    @BeforeEach
    void registerWrite() throws Exception {
        effects.set(0);
        attempts.set(0);
        modelTurns.set(0);
        var schema =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(
                                "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
        if (!registry.snapshot().containsKey("bad_result_fixture"))
            registry.register(
                    "bad_result_fixture",
                    "Invalid result",
                    schema,
                    false,
                    (context, args) -> Map.of("count", "wrong"),
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(
                                    "{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\"}},\"required\":[\"count\"]}"));
        if (!registry.snapshot().containsKey("timeout_fixture"))
            registry.register(
                    "timeout_fixture",
                    "Slow read",
                    schema,
                    false,
                    (context, args) -> {
                        attempts.incrementAndGet();
                        Thread.sleep(15);
                        context.checkActive();
                        return 42;
                    });
        if (!registry.snapshot().containsKey("retry_fixture"))
            registry.register(
                    "retry_fixture",
                    "Transient read",
                    schema,
                    false,
                    (context, args) -> {
                        if (attempts.incrementAndGet() < 3) throw new java.io.IOException();
                        return 42;
                    });
        if (!registry.snapshot().containsKey("permanent_fixture"))
            registry.register(
                    "permanent_fixture",
                    "Unavailable read",
                    schema,
                    false,
                    (context, args) -> {
                        attempts.incrementAndGet();
                        throw new java.io.IOException();
                    });
        if (!registry.snapshot().containsKey("write_fixture"))
            registry.register(
                    "write_fixture",
                    "Fixture uncertain write",
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(
                                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"),
                    true,
                    (context, args) -> {
                        effects.incrementAndGet();
                        throw new java.io.IOException("do not expose upstream details");
                    });
    }

    @org.springframework.beans.factory.annotation.Autowired
    org.streamagent.domain.security.AgentAcl acl;

    @org.junit.jupiter.api.BeforeEach
    void authorizeFixtureTools() {
        var old = acl.get("default", "", "");
        var permissions =
                java.util.List.of(
                                "math_calculate",
                                "write_fixture",
                                "retry_fixture",
                                "permanent_fixture",
                                "bad_result_fixture",
                                "timeout_fixture")
                        .stream()
                        .map(
                                name ->
                                        new org.streamagent.domain.security.AgentAcl.Permission(
                                                "tool:" + name, java.util.Set.of("invoke")))
                        .toList();
        acl.save(
                "default",
                new org.streamagent.domain.security.AgentAcl.Policy(
                        "default", "", "", old.revision(), permissions),
                "test");
    }

    String run(WirePeer peer, String query) throws Exception {
        peer.text(query);
        return peer.await("generation.started").path("run_id").asText();
    }

    @Test
    void nativeModelRetryReusesCompletedToolsAndStopsAfterVisibleContentOrRetryLimit()
            throws Exception {
        for (String query : List.of("model-transient", "model-partial", "model-always"))
            try (var peer = new WirePeer(port)) {
                modelTurns.set(0);
                String run = run(peer, query);
                peer.await(
                        query.equals("model-transient")
                                ? "generation.completed"
                                : "generation.failed");
                var calls = ledger.calls(peer.credentials.path("session_id").asText(), run);
                assertEquals(1, calls.size(), "model retries must not replay completed tools");
                assertEquals("COMPLETED", calls.getFirst().get("status"));
                assertEquals(
                        query.equals("model-transient") ? 2 : query.equals("model-partial") ? 1 : 3,
                        modelTurns.get());
            }
    }

    @Test
    void rejectsInvalidToolResultBeforeModelContext() throws Exception {
        try (var peer = new WirePeer(port)) {
            String run = run(peer, "bad-result");
            peer.await("generation.completed");
            var call = ledger.calls(peer.credentials.path("session_id").asText(), run).getFirst();
            assertEquals("FAILED", call.get("status"));
            assertEquals(1, call.get("attempts"));
            assertFalse(call.get("result_json").toString().contains("wrong"));
        }
    }

    @Test
    void retriesTransientReadsAndPersistsAttemptCount() throws Exception {
        for (String query : List.of("retry", "permanent"))
            try (var peer = new WirePeer(port)) {
                attempts.set(0);
                String run = run(peer, query);
                peer.await("generation.completed");
                assertEquals(3, attempts.get());
                var call =
                        ledger.calls(peer.credentials.path("session_id").asText(), run).getFirst();
                assertEquals(3, call.get("attempts"));
                assertEquals(query.equals("retry") ? "COMPLETED" : "FAILED", call.get("status"));
            }
    }

    @Test
    void individualReadTimeoutReturnsErrorToAgentWithoutFailingRun() throws Exception {
        try (var peer = new WirePeer(port)) {
            String run = run(peer, "timeout");
            peer.await("generation.completed");
            var call = ledger.calls(peer.credentials.path("session_id").asText(), run).getFirst();
            assertEquals("FAILED", call.get("status"));
            assertEquals(3, call.get("attempts"));
            assertTrue(call.get("result_json").toString().contains("tool_timeout"));
        }
    }

    @Test
    void invokesValidatedFunctionAndPreservesAudit() throws Exception {
        try (var peer = new WirePeer(port)) {
            String run = run(peer, "calculate");
            peer.await("generation.completed");
            var calls = ledger.calls(peer.credentials.path("session_id").asText(), run);
            assertEquals(1, calls.size());
            assertEquals("COMPLETED", calls.getFirst().get("status"));
            assertTrue(calls.getFirst().get("result_json").toString().contains("42"));
            assertFalse(calls.getFirst().containsKey("arguments"));
            assertTrue(ledger.calls("other-session", run).isEmpty());
        }
    }

    @Test
    void rejectsUnlistedToolsAndDuplicateJsonArguments() throws Exception {
        for (String query : List.of("denied", "invalid"))
            try (var peer = new WirePeer(port)) {
                String run = run(peer, query);
                peer.await("generation.completed");
                var calls = ledger.calls(peer.credentials.path("session_id").asText(), run);
                assertEquals("FAILED", calls.getFirst().get("status"));
                assertTrue(
                        calls.getFirst()
                                .get("result_json")
                                .toString()
                                .contains(
                                        query.equals("denied")
                                                ? "tool_not_advertised"
                                                : "invalid_tool_arguments"));
                if (query.equals("invalid"))
                    assertTrue(
                            calls.getFirst()
                                    .get("result_json")
                                    .toString()
                                    .contains("input_schema"));
            }
    }

    @Test
    void haltsUncertainWritesAndLimitsPlanningLoops() throws Exception {
        try (var peer = new WirePeer(port)) {
            String run = run(peer, "write");
            var failed = peer.await("generation.failed");
            assertTrue(failed.path("text").asText().contains("uncertain"));
            assertFalse(failed.toString().contains("upstream details"));
            assertEquals(
                    "UNKNOWN",
                    ledger.calls(peer.credentials.path("session_id").asText(), run)
                            .getFirst()
                            .get("status"));
            assertEquals(1, effects.get());
        }
        try (var peer = new WirePeer(port)) {
            String run = run(peer, "loop");
            peer.await("generation.completed");
            assertEquals(3, ledger.calls(peer.credentials.path("session_id").asText(), run).size());
        }
    }
}
