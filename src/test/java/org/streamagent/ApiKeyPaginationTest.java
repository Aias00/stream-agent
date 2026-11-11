package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Stream;

class ApiKeyPaginationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void activeKeysRemainVisibleAndAllHistoryCanBePagedWithoutLeakingAnotherApplication(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            f.client("beta");
            var oldest = f.key("alpha").credential();
            f.base.db.update("UPDATE agent_api_key SET created_at=1 WHERE key_id=?", oldest.id());
            var newest = f.key("alpha").credential();
            var expected = new ArrayList<ApiAccess.KeyInfo>();
            long future = f.base.store.now() + 3600000;
            for (int i = 0; i < 237; i++) {
                String id = String.format("00000000-0000-0000-0000-%012d", i);
                long created = 1000 + i / 3;
                boolean revoked = i % 2 == 0;
                long expiry = revoked ? future : 1;
                insert(f, id, "alpha", created, expiry, revoked);
                expected.add(
                        new ApiAccess.KeyInfo(
                                id, "alpha", Set.of("tasks:read"), expiry, revoked, created));
            }
            insert(f, "ffffffff-ffff-ffff-ffff-ffffffffffff", "beta", future, future, true);
            expected.sort(
                    Comparator.comparingLong(ApiAccess.KeyInfo::createdAt)
                            .thenComparing(ApiAccess.KeyInfo::id)
                            .reversed());

            var first = f.access.keys("alpha", 17, null);
            assertEquals(
                    List.of(newest.id(), oldest.id()),
                    first.items().subList(0, 2).stream().map(ApiAccess.KeyInfo::id).toList());
            assertEquals(19, first.items().size());
            assertNotNull(first.nextCursor());
            var history = new ArrayList<>(first.items().subList(2, first.items().size()));
            String cursor = first.nextCursor();
            int pages = 0;
            while (cursor != null) {
                assertTrue(++pages < 20, "history cursor must advance");
                var next = f.access.keys("alpha", 17, cursor);
                assertTrue(next.items().size() <= 17);
                assertTrue(
                        next.items().stream()
                                .allMatch(
                                        k ->
                                                k.clientId().equals("alpha")
                                                        && (k.revoked() || k.expiresAt() == 1)));
                history.addAll(next.items());
                cursor = next.nextCursor();
            }
            assertEquals(expected, history);
            assertEquals(237, history.stream().map(ApiAccess.KeyInfo::id).distinct().count());
            var legacy = f.access.keys("alpha");
            assertEquals(102, legacy.size());
            assertTrue(legacy.stream().anyMatch(k -> k.id().equals(oldest.id())));
            assertTrue(legacy.stream().anyMatch(k -> k.id().equals(newest.id())));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void invalidLimitsAndApplicationBoundCursorsAreRejected(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            f.client("beta");
            insert(f, "00000000-0000-0000-0000-000000000001", "alpha", 1, 1, true);
            insert(f, "00000000-0000-0000-0000-000000000002", "alpha", 2, 1, true);
            var first = f.access.keys("alpha", 1, null);
            assertNotNull(first.nextCursor());
            assertProblem("INVALID_KEY_PAGE_LIMIT", () -> f.access.keys("alpha", 0, null));
            assertProblem("INVALID_KEY_PAGE_LIMIT", () -> f.access.keys("alpha", 101, null));
            assertProblem("INVALID_KEY_CURSOR", () -> f.access.keys("beta", 1, first.nextCursor()));
            for (String malformed :
                    List.of(
                            "",
                            "bad cursor",
                            "a",
                            "A".repeat(193),
                            cursor("alpha|1|not-a-uuid"),
                            cursor("alpha|-1|00000000-0000-0000-0000-000000000001"),
                            cursor(
                                    "alpha|9999999999999999999|00000000-0000-0000-0000-000000000001")))
                assertProblem("INVALID_KEY_CURSOR", () -> f.access.keys("alpha", 1, malformed));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.access.keys("absent", 1, null)).status);
            assertNull(f.access.keys("beta", 1, null).nextCursor());
            assertTrue(f.access.keys("beta", 1, null).items().isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void keyRotationAndRevocationRemainManageableAfterMoreThanOneHundredHistoricalKeys(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var old = f.key("alpha").credential();
            f.base.db.update("UPDATE agent_api_key SET created_at=1 WHERE key_id=?", old.id());
            for (int i = 0; i < 101; i++)
                insert(
                        f,
                        String.format("00000000-0000-0000-0000-%012d", i),
                        "alpha",
                        10 + i,
                        1,
                        true);
            var replacement = f.key("alpha").credential();
            var page = f.access.keys("alpha", 1, null);
            assertEquals(
                    Set.of(old.id(), replacement.id()),
                    new HashSet<>(
                            page.items().subList(0, 2).stream()
                                    .map(ApiAccess.KeyInfo::id)
                                    .toList()));
            f.access.revoke("alpha", old.id(), "admin");
            var refreshed = f.access.keys("alpha", 100, null);
            assertEquals(replacement.id(), refreshed.items().getFirst().id());
            String cursor = refreshed.nextCursor();
            boolean found =
                    refreshed.items().stream()
                            .anyMatch(k -> k.id().equals(old.id()) && k.revoked());
            while (cursor != null) {
                var next = f.access.keys("alpha", 100, cursor);
                found |=
                        next.items().stream().anyMatch(k -> k.id().equals(old.id()) && k.revoked());
                cursor = next.nextCursor();
            }
            assertTrue(found, "revoked old key remains available in history");
        }
    }

    private static void insert(
            ApiPlatformTest.Fixture f,
            String id,
            String client,
            long created,
            long expiry,
            boolean revoked) {
        f.base.db.update(
                "INSERT INTO"
                    + " agent_api_key(key_id,client_id,secret_hash,scopes_json,expires_at,revoked,created_at)"
                    + " VALUES(?,?,?,?,?,?,?)",
                id,
                client,
                ApiAccess.hash(id),
                "[\"tasks:read\"]",
                expiry,
                revoked,
                created);
    }

    private static String cursor(String raw) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }

    private static void assertProblem(String code, Runnable work) {
        var problem = assertThrows(ApiProblem.class, work::run);
        assertEquals(400, problem.status);
        assertEquals(code, problem.code);
    }
}
