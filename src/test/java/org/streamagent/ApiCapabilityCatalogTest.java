package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.ApiAccess;

import java.util.*;
import java.util.stream.Stream;

class ApiCapabilityCatalogTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void authorizedVersionsRemainDiscoverableBeyondGlobalFirstPage(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var original = f.access.definition("generate.text", "1", true);
            for (int i = 0; i < 100; i++)
                insert(f, original, "a" + String.format(Locale.ROOT, "%03d", i), "1");
            insert(f, original, "z.catalog", "1");
            insert(f, original, "z.catalog", "2");
            var c = f.client("alpha");
            c =
                    f.access.save(
                            new ApiAccess.Client(
                                    c.id(),
                                    c.name(),
                                    c.environment(),
                                    true,
                                    c.revision(),
                                    Set.of("generate.text@1", "z.catalog@2"),
                                    c.scopes(),
                                    c.maxPending(),
                                    c.maxRunning(),
                                    c.requestsPerMinute(),
                                    c.dailyTokens(),
                                    c.maxTaskSeconds()),
                            "admin");
            assertEquals(
                    List.of("generate.text@1", "z.catalog@2"), names(f.access.capabilities(c)));
            f.access.enableCapability("z.catalog", "2", false, "admin");
            assertEquals(List.of("generate.text@1"), names(f.access.capabilities(c)));
            var none =
                    f.access.save(
                            new ApiAccess.Client(
                                    c.id(),
                                    c.name(),
                                    c.environment(),
                                    true,
                                    c.revision(),
                                    Set.of(),
                                    c.scopes(),
                                    c.maxPending(),
                                    c.maxRunning(),
                                    c.requestsPerMinute(),
                                    c.dailyTokens(),
                                    c.maxTaskSeconds()),
                            "admin");
            assertTrue(f.access.capabilities(none).isEmpty());
        }
    }

    private static List<String> names(List<ApiAccess.Definition> definitions) {
        return definitions.stream()
                .map(d -> d.capability().id() + "@" + d.capability().version())
                .toList();
    }

    private static void insert(
            ApiPlatformTest.Fixture f, ApiAccess.Definition original, String id, String version) {
        var c = original.capability();
        var definition =
                new ApiAccess.Definition(
                        new ApiAccess.Capability(
                                id,
                                version,
                                c.agentId(),
                                c.inputSchema(),
                                c.resultSchema(),
                                c.deadlineSeconds()),
                        original.agent(),
                        original.schemaHash());
        f.base.db.update(
                "INSERT INTO"
                    + " agent_api_capability(capability_id,version,enabled,agent_id,definition_json,created_at)"
                    + " VALUES(?,?,TRUE,?,?,?)",
                id,
                version,
                c.agentId(),
                f.access.encode(definition),
                f.base.store.now());
    }
}
