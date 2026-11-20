package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.streamagent.domain.access.*;

import java.nio.file.*;
import java.util.*;

class DeclarativeContextRetentionPolicyTest {
    @TempDir Path directory;

    static ObjectNode policy() throws Exception {
        return (ObjectNode)
                ApiPlatformTest.JSON.readTree(
                        """
                        {"client":"alpha","created_after":0,"orphan_ms":1000,"success_ms":2000,
                         "failure_ms":3000,"cancel_ms":0,"usage_providers":[]}
                        """);
    }

    Path file(String content) throws Exception {
        return Files.writeString(Files.createTempFile(directory, "retention-", ".json"), content);
    }

    Path configuration(JsonNode... values) throws Exception {
        var root = ApiPlatformTest.JSON.createObjectNode().put("schema_version", 1);
        var array = root.putArray("policies");
        for (var value : values) array.add(value);
        return file(root.toString());
    }

    DeclarativeContextRetentionPolicyProvider load(Path file, ContextResourceUsage... usages) {
        return new DeclarativeContextRetentionPolicyProvider(file.toString(), List.of(usages));
    }

    void rejects(String content) throws Exception {
        var path = file(content);
        assertThrows(IllegalArgumentException.class, () -> load(path), content);
    }

    @Test
    void emptyPathDisablesDeclarationsAndApiDisabledDoesNotLoadOrRequireDependencies() {
        assertTrue(
                new DeclarativeContextRetentionPolicyProvider("", List.of()).policies().isEmpty());
        new ApplicationContextRunner()
                .withUserConfiguration(DeclarativeContextRetentionPolicyProvider.class)
                .withPropertyValues(
                        "agent.api.enabled=false",
                        "agent.api.context.retention-policies-file=relative")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertTrue(
                                    context.getBeansOfType(
                                                    DeclarativeContextRetentionPolicyProvider.class)
                                            .isEmpty());
                        });
        new ApplicationContextRunner()
                .withUserConfiguration(
                        DeclarativeContextRetentionPolicyProvider.class,
                        ContextRetentionPolicies.class)
                .withPropertyValues("agent.api.enabled=true")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertFalse(context.getBean(ContextRetentionPolicies.class).enabled());
                        });
    }

    @Test
    void validDeclarationsUseExistingPolicyAndImmutableRegistry() throws Exception {
        var usage = mock(ContextResourceUsage.class);
        when(usage.id()).thenReturn("fixture.usage");
        var alpha = policy();
        alpha.putArray("usage_providers").add("fixture.usage");
        var beta = policy().put("client", "beta");
        var provider = load(configuration(alpha, beta), usage);
        var registry = new ContextRetentionPolicies(List.of(provider), List.of(usage));
        assertTrue(registry.enabled());
        var actual = registry.policy("alpha");
        assertEquals(
                new ContextRetentionPolicy(
                        "alpha", 0, 1000, 2000, 3000, 0, Set.of("fixture.usage")),
                actual);
        assertSame(usage, registry.provider("fixture.usage"));
        assertEquals(0, actual.window(new ContextResourceUsage.Proof(1, 0, 0, 4, false)));
        assertThrows(UnsupportedOperationException.class, () -> provider.policies().clear());
        assertThrows(UnsupportedOperationException.class, () -> actual.usageProviders().clear());
    }

    @Test
    void springLoadsFileAndChecksBeanConflictsBeforeCleanup() throws Exception {
        var path = configuration(policy());
        var runner =
                new ApplicationContextRunner()
                        .withUserConfiguration(
                                DeclarativeContextRetentionPolicyProvider.class,
                                ContextRetentionPolicies.class)
                        .withPropertyValues(
                                "agent.api.enabled=true",
                                "agent.api.context.retention-policies-file=" + path);
        runner.run(
                context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(ContextRetentionPolicies.class).policy("alpha"));
                });
        runner.withBean(
                        "existing",
                        ContextRetentionPolicy.Provider.class,
                        () ->
                                () ->
                                        List.of(
                                                new ContextRetentionPolicy(
                                                        "alpha", 0, 1000, 0, 0, 0, Set.of())))
                .run(
                        context ->
                                assertInstanceOf(
                                        IllegalArgumentException.class,
                                        rootCause(context.getStartupFailure())));
    }

    static Throwable rootCause(Throwable failure) {
        assertNotNull(failure);
        while (failure.getCause() != null) failure = failure.getCause();
        return failure;
    }

    @Test
    void declarationsRejectUnavailableProvidersAtStartupWhileLegacyBeansRemainCompatible()
            throws Exception {
        var value = policy();
        value.putArray("usage_providers").add("missing.provider");
        var path = configuration(value);
        assertThrows(IllegalArgumentException.class, () -> load(path));
        new ApplicationContextRunner()
                .withUserConfiguration(
                        DeclarativeContextRetentionPolicyProvider.class,
                        ContextRetentionPolicies.class)
                .withPropertyValues(
                        "agent.api.enabled=true",
                        "agent.api.context.retention-policies-file=" + path)
                .run(
                        context ->
                                assertInstanceOf(
                                        IllegalArgumentException.class,
                                        rootCause(context.getStartupFailure())));
        var legacy =
                new ContextRetentionPolicy("alpha", 0, 1000, 0, 0, 0, Set.of("missing.provider"));
        var registry = new ContextRetentionPolicies(List.of(() -> List.of(legacy)), List.of());
        assertNotNull(registry.policy("alpha"));
        assertThrows(IllegalStateException.class, () -> registry.provider("missing.provider"));
    }

    @Test
    void fileMustBeExistingAbsoluteRegularAndBoundedEvenWithWhitespace() throws Exception {
        for (var path :
                List.of(
                        Path.of("relative.json"),
                        directory.resolve("missing"),
                        directory,
                        Path.of(" "))) {
            assertThrows(IllegalArgumentException.class, () -> load(path));
        }
        var content = Files.readString(configuration(policy()));
        var exact = file(content + " ".repeat(262144 - content.length()));
        assertEquals(1, load(exact).policies().size());
        Files.writeString(exact, " ", StandardOpenOption.APPEND);
        assertThrows(IllegalArgumentException.class, () -> load(exact));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DeclarativeContextRetentionPolicyProvider((String) null, List.of()));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "null",
                "[]",
                "{}",
                "{\"schema_version\":1}",
                "{\"schema_version\":2,\"policies\":[{}]}",
                "{\"schema_version\":\"1\",\"policies\":[{}]}",
                "{\"schema_version\":1.0,\"policies\":[{}]}",
                "{\"schema_version\":true,\"policies\":[{}]}",
                "{\"schema_version\":1,\"policies\":null}",
                "{\"schema_version\":1,\"policies\":{}}",
                "{\"schema_version\":1,\"policies\":[]}",
                "{\"schema_version\":1,\"policies\":[null]}",
                "{\"schema_version\":1,\"policies\":[5]}",
                "{\"schema_version\":1,\"schema_version\":1,\"policies\":[{}]}"
            })
    void invalidRootAndSchemaFailClosed(String content) throws Exception {
        rejects(content);
    }

    @Test
    void rejectsUnknownFieldsDuplicateKeysTrailingContentAndNonJsonSyntax() throws Exception {
        var content = Files.readString(configuration(policy()));
        for (var invalid :
                List.of(
                        content + " {}",
                        content + " null",
                        content + " trailing",
                        content.replace(
                                "\"schema_version\":1", "\"schema_version\":1,\"extra\":true"),
                        content.replace(
                                "\"client\":\"alpha\"",
                                "\"client\":\"alpha\",\"client\":\"alpha\""),
                        content.replace(
                                "\"orphan_ms\":1000", "\"orphan_ms\":1000,\"orphan_ms\":1000"),
                        content.replace("\"client\":\"alpha\"", "'client':'alpha'"),
                        "/*comment*/" + content,
                        content.replace("\"orphan_ms\":1000", "\"orphan_ms\":NaN")))
            rejects(invalid);
        var unknown = policy().put("extra", true);
        assertThrows(IllegalArgumentException.class, () -> load(configuration(unknown)));
    }

    @Test
    void allFieldsRequiredAndStrictlyTyped() throws Exception {
        var original = policy();
        for (var field :
                List.of(
                        "client",
                        "created_after",
                        "orphan_ms",
                        "success_ms",
                        "failure_ms",
                        "cancel_ms",
                        "usage_providers")) {
            var missing = original.deepCopy();
            missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> load(configuration(missing)), field);
            var nulled = original.deepCopy().putNull(field);
            assertThrows(IllegalArgumentException.class, () -> load(configuration(nulled)), field);
            for (var wrong : List.of("true", "{}", "1.5", "\"1000\"")) {
                if (field.equals("client") && wrong.equals("\"1000\"")) continue;
                var value = original.deepCopy();
                value.set(field, ApiPlatformTest.JSON.readTree(wrong));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> load(configuration(value)),
                        field + ": " + wrong);
            }
        }
    }

    @Test
    void validatesClientCohortAndAllWindowBoundariesWithoutNumericCoercion() throws Exception {
        for (var client : List.of("", "has space", "bad.client", "a".repeat(65)))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> load(configuration(policy().put("client", client))));
        for (var field : List.of("orphan_ms", "success_ms", "failure_ms", "cancel_ms")) {
            for (long value : new long[] {-1, 1, 999, 31536000001L})
                assertThrows(
                        IllegalArgumentException.class,
                        () -> load(configuration(policy().put(field, value))));
            for (long value : new long[] {0, 1000, 31536000000L})
                assertEquals(1, load(configuration(policy().put(field, value))).policies().size());
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(policy().put("created_after", -1))));
        assertEquals(
                Long.MAX_VALUE,
                load(configuration(policy().put("created_after", Long.MAX_VALUE)))
                        .policies()
                        .getFirst()
                        .createdAfter());
        rejects(
                Files.readString(configuration(policy()))
                        .replace("\"created_after\":0", "\"created_after\":9223372036854775808"));
        assertEquals(
                1, load(configuration(policy().put("client", "a".repeat(64)))).policies().size());
    }

    @Test
    void providerIdsAreBoundedUniqueAndAvailable() throws Exception {
        for (var invalid :
                List.of(
                        "[null]",
                        "[1]",
                        "[\"\"]",
                        "[\"UPPER\"]",
                        "[\"a_b\"]",
                        "[\"a\",\"a\"]",
                        "[\"" + "a".repeat(65) + "\"]")) {
            var p = policy();
            p.set("usage_providers", ApiPlatformTest.JSON.readTree(invalid));
            assertThrows(IllegalArgumentException.class, () -> load(configuration(p)));
        }
        var p = policy();
        var ids = p.putArray("usage_providers");
        var usages = new ArrayList<ContextResourceUsage>();
        for (int i = 0; i < 16; i++) {
            var usage = mock(ContextResourceUsage.class);
            when(usage.id()).thenReturn("fixture." + i);
            ids.add(usage.id());
            usages.add(usage);
        }
        assertEquals(
                16,
                load(configuration(p), usages.toArray(ContextResourceUsage[]::new))
                        .policies()
                        .getFirst()
                        .usageProviders()
                        .size());
        ids.add("fixture.16");
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(p), usages.toArray(ContextResourceUsage[]::new)));
    }

    @Test
    void rejectsDuplicateClientsAndMoreThan128Policies() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> load(configuration(policy(), policy())));
        var values = new ArrayList<JsonNode>();
        for (int i = 0; i < 128; i++) values.add(policy().put("client", "client-" + i));
        assertEquals(128, load(configuration(values.toArray(JsonNode[]::new))).policies().size());
        values.add(policy().put("client", "client-128"));
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(values.toArray(JsonNode[]::new))));
    }
}
