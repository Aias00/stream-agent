package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;

import java.util.*;
import java.util.stream.Stream;

class ExecutionEnginePublicationTest {
    @Test
    void resourceBridgeAcceptsOnlyExplicitResourceReadTools() {
        try (var proxy = new org.streamagent.worker.engine.RunModelProxy(ApiPlatformTest.JSON)) {
            var pi =
                    new org.streamagent.worker.engine.PiProcessEngine(
                                    java.util.List.of("/bin/sh"),
                                    java.nio.file.Path.of(System.getProperty("java.io.tmpdir")),
                                    java.util.Map.of(),
                                    ApiPlatformTest.JSON,
                                    1024)
                            .withModelProxy(
                                    proxy,
                                    b ->
                                            new org.streamagent.worker.engine.RunModelProxy.Target(
                                                    java.net.URI.create(
                                                            "http://127.0.0.1:1/v1/chat/completions"),
                                                    "key",
                                                    b.model()))
                            .withResourceTools();
            var engines = new ExecutionEngines(java.util.List.of(pi), true, "pi@1.5.2");
            var ref = new ExecutionEngineSelection("pi", "1.5.2", null);
            assertNotNull(engines.require(ref, null, java.util.Set.of("resource_read")));
            assertThrows(
                    ExecutionCapabilities.Unavailable.class,
                    () -> engines.require(ref, null, java.util.Set.of("github_review_submit")));
            assertThrows(
                    ExecutionCapabilities.Unavailable.class,
                    () -> engines.require(ref, null, java.util.Set.of("bash")));
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final ExecutionEngineSelection REF =
            new ExecutionEngineSelection(
                    "fixture", "1", ApiPlatformTest.JSON.createObjectNode().put("mode", "echo"));

    static ExecutionEngines catalog(boolean enabled) {
        return new ExecutionEngines(
                List.of(new ExternalEngineExecutorTest.Engine(reactor.core.publisher.Flux.empty())),
                enabled,
                "fixture@1");
    }

    static ApiAccess.Capability capability(ApiAccess.Capability old) {
        return new ApiAccess.Capability(
                "external.text",
                "1",
                old.agentId(),
                old.inputSchema(),
                old.resultSchema(),
                120,
                null,
                null,
                null,
                REF);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publishingIsOptInVersionPinnedAndImmutable(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var legacy = f.access.definition("generate.text", "1", true);
            var original = ApiPlatformTest.JSON.writeValueAsString(legacy);
            assertFalse(ApiPlatformTest.JSON.readTree(original).has("engine"));
            assertFalse(ApiPlatformTest.JSON.valueToTree(legacy.capability()).has("engine"));
            assertEquals(
                    original,
                    ApiPlatformTest.JSON.writeValueAsString(
                            ApiPlatformTest.JSON.readValue(original, ApiAccess.Definition.class)));
            var proposed = capability(legacy.capability());
            ReflectionTestUtils.setField(f.access, "executionEngines", catalog(false));
            assertEquals(
                    "EXECUTION_ENGINE_UNAVAILABLE",
                    assertThrows(ApiProblem.class, () -> f.access.register(proposed, "admin"))
                            .code);
            ReflectionTestUtils.setField(f.access, "executionEngines", catalog(true));
            f.access.register(proposed, "admin");
            var frozen = f.access.definition("external.text", "1", true);
            assertEquals(REF, frozen.engine());
            assertEquals("fixture", f.access.runtimeDescriptor(frozen).id());
            var copied = frozen.engine().config();
            ((com.fasterxml.jackson.databind.node.ObjectNode) copied).put("mode", "changed");
            assertEquals(
                    "echo",
                    f.access
                            .definition("external.text", "1", true)
                            .engine()
                            .config()
                            .path("mode")
                            .asText());
            assertEquals(
                    original,
                    ApiPlatformTest.JSON.writeValueAsString(
                            f.access.definition("generate.text", "1", true)));
            ReflectionTestUtils.setField(f.access, "executionEngines", catalog(false));
            assertThrows(
                    ExecutionCapabilities.Unavailable.class,
                    () -> f.access.runtimeDescriptor(frozen));
            assertEquals(REF, f.access.definition("external.text", "1", false).engine());
        }
    }

    @Test
    void configurationAndUnsupportedToolsCannotBeSmuggledThroughRegistration() {
        var input = ApiPlatformTest.JSON.createObjectNode().put("name", "initial");
        var ref = new ExecutionEngineSelection("fixture", "1", input);
        input.put("name", "changed");
        assertEquals("initial", ref.config().path("name").asText());
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () -> catalog(true).require(ref, null, true));
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () -> new ExecutionEngines(List.of(), true, "").require(ref, null, false));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExecutionEngineSelection("native", "2", null));
        var nested = ApiPlatformTest.JSON.createObjectNode();
        var cursor = nested;
        for (int i = 0; i < 30; i++) cursor = cursor.putObject("x");
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExecutionEngineSelection("fixture", "1", nested));
    }
}
