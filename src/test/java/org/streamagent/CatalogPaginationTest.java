package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.model.ExecutionSelection.*;

import java.util.*;
import java.util.function.*;
import java.util.stream.Stream;

class CatalogPaginationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static <T> List<T> all(Function<String, CatalogPage<T>> fetch) {
        var result = new ArrayList<T>();
        String cursor = null;
        int pages = 0;
        do {
            var page = fetch.apply(cursor);
            result.addAll(page.items());
            cursor = page.nextCursor();
            assertTrue(++pages < 20, "cursor must progress");
        } while (cursor != null);
        return result;
    }

    @ParameterizedTest
    @MethodSource("databases")
    void everyApplicationModelAndProfileRemainsEditablePastOneHundred(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var expected = new ArrayList<String>();
            for (int i = 0; i < 107; i++) {
                String id = String.format(Locale.ROOT, "entry%03d", i);
                expected.add(id);
                f.client(id);
                f.catalog.save(new ModelBinding(id, 0, id, true, "default", "example"), "admin");
                f.catalog.save(
                        new ExecutionProfile(id, 0, id, true, 120, 90, 15, 16000, 2048, 64000),
                        "admin");
            }
            assertEquals(
                    expected,
                    all(cursor -> f.access.clients(31, cursor)).stream()
                            .map(ApiAccess.Client::id)
                            .toList());
            assertEquals(
                    expected,
                    all(cursor -> f.catalog.models(31, cursor)).stream()
                            .map(ModelBinding::id)
                            .toList());
            assertEquals(
                    expected,
                    all(cursor -> f.catalog.profiles(31, cursor)).stream()
                            .map(ExecutionProfile::id)
                            .toList());
            var last = all(cursor -> f.catalog.models(100, cursor)).getLast();
            f.catalog.save(
                    new ModelBinding(
                            last.id(),
                            last.revision(),
                            "Changed",
                            false,
                            last.route(),
                            last.model()),
                    "admin");
            assertEquals("Changed", all(cursor -> f.catalog.models(100, cursor)).getLast().name());
            var first = f.access.clients(31, null);
            f.client("aaa-before-cursor");
            f.client("zzz-after-cursor");
            var remaining =
                    all(
                            cursor ->
                                    f.access.clients(
                                            31, cursor == null ? first.nextCursor() : cursor));
            assertEquals(77, remaining.size());
            assertEquals("entry031", remaining.getFirst().id());
            assertEquals("zzz-after-cursor", remaining.getLast().id());
            assertEquals(
                    400,
                    assertThrows(ApiProblem.class, () -> f.catalog.models(100, first.nextCursor()))
                            .status);
            assertEquals(
                    400, assertThrows(ApiProblem.class, () -> f.access.clients(0, null)).status);
            assertEquals(
                    400,
                    assertThrows(ApiProblem.class, () -> f.catalog.profiles(101, null)).status);
            assertEquals(
                    400,
                    assertThrows(ApiProblem.class, () -> f.access.clients(100, "bad-cursor"))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void protocolIsFilteredBeforePagingAndVersionCursorIsStable(String backend) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            for (int i = 0; i < 105; i++)
                f.access.register(
                        new ApiAccess.Capability(
                                "a." + String.format(Locale.ROOT, "%03d", i),
                                "1",
                                "generate",
                                ApiAgentTaskAccessTest.INPUT,
                                ApiAgentTaskAccessTest.OUTPUT,
                                120),
                        "admin");
            f.access.registerAgentTask(
                    new ApiAccess.Capability(
                            "read.public",
                            "3",
                            "reader",
                            ApiAgentTaskAccessTest.INPUT,
                            ApiAgentTaskAccessTest.OUTPUT,
                            120),
                    ApiAgentTaskAccessTest.policy(),
                    "admin");
            var first = f.access.adminCapabilities(1, null, 2);
            assertEquals(
                    "2",
                    ((ApiAccess.Definition) first.items().getFirst().get("definition"))
                            .capability()
                            .version());
            assertNotNull(first.nextCursor());
            var second = f.access.adminCapabilities(1, first.nextCursor(), 2);
            assertEquals(
                    "3",
                    ((ApiAccess.Definition) second.items().getFirst().get("definition"))
                            .capability()
                            .version());
            assertNull(second.nextCursor());
            assertEquals(108, all(cursor -> f.access.adminCapabilities(31, cursor, null)).size());
            assertEquals(
                    400,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.adminCapabilities(31, first.nextCursor(), null))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationIndexesLegacyProtocolsWithoutChangingDefinitions(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(f.db.getDataSource()).target("40").load().migrate();
            var bodies =
                    List.of(
                            "{\"agent\":{\"systemPrompt\":\"contains agentTaskPolicy text\"}}",
                            "{\"agentTaskPolicy\":null}",
                            "{\"agentTaskPolicy\":{\"version\":1}}");
            // More than one migration page proves backfill advances its composite cursor.
            for (int i = 0; i < 260; i++)
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_capability(capability_id,version,enabled,agent_id,definition_json,created_at)"
                            + " VALUES(?,'1',TRUE,'agent',?,1)",
                        String.format(Locale.ROOT, "legacy.%03d", i),
                        bodies.get(i % 3));
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            assertEquals(
                    86,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability WHERE protocol_version=2",
                            Integer.class));
            for (int i : new int[] {0, 1, 2, 257, 258, 259})
                assertEquals(
                        bodies.get(i % 3),
                        f.db.queryForObject(
                                "SELECT definition_json FROM agent_api_capability WHERE"
                                        + " capability_id=?",
                                String.class,
                                String.format(Locale.ROOT, "legacy.%03d", i)));
        }
    }
}
