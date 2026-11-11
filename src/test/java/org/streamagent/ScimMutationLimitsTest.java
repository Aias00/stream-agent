package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.security.ScimAccess;
import org.streamagent.domain.security.ScimMutationLimits;
import org.streamagent.domain.security.ScimProtocol;
import org.streamagent.domain.security.ScimSettings;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ScimMutationLimitsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static ScimAccess access(OidcLoginTest.Setup s, int limit) throws Exception {
        return new ScimAccess(
                new ScimSettings(
                        true,
                        List.of(
                                new ScimSettings.Tenant(
                                        "team",
                                        Set.of(
                                                OidcLoginTest.hash(ScimUsersTest.KEY),
                                                OidcLoginTest.hash("r".repeat(43))),
                                        Set.of("member")),
                                new ScimSettings.Tenant(
                                        "other",
                                        Set.of(OidcLoginTest.hash("o".repeat(43))),
                                        Set.of("member"))),
                        8,
                        60,
                        1200,
                        limit),
                s.logins.settings(),
                s.settings);
    }

    static ScimMutationLimits limiter(DurableStoreTest.Fixture f, OidcLoginTest.Setup s, int limit)
            throws Exception {
        return new ScimMutationLimits(
                access(s, limit), s.base.organization.base.governance, f.db, f.store);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void independentNodesShareOneWriteBudgetAndRotationDoesNotResetIt(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = limiter(f, s, 5);
            var second = limiter(f, s, 5);
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 12; i++) {
                var node = i % 2 == 0 ? first : second;
                results.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    try {
                                        node.admit("team", ScimUsersTest.HEADERS);
                                        return true;
                                    } catch (ScimProtocol.Invalid limited) {
                                        assertEquals(429, limited.status);
                                        return false;
                                    }
                                }));
            }
            start.countDown();
            int accepted = 0;
            for (var result : results) if (result.get(10, TimeUnit.SECONDS)) accepted++;
            assertEquals(5, accepted);
            assertEquals(
                    5,
                    f.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Integer.class));
            assertEquals(
                    429,
                    assertThrows(
                                    ScimProtocol.Invalid.class,
                                    () -> second.admit("team", List.of("Bearer " + "r".repeat(43))))
                            .status);
            second.admit("other", List.of("Bearer " + "o".repeat(43)));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='other'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void businessRollbackDoesNotRefundAdmissionAndNestedAdmissionIsRejected(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var limiter = limiter(f, s, 1);
            limiter.admit("team", ScimUsersTest.HEADERS);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        f.db.update(
                                                "UPDATE agent_tenant_policy SET daily_tokens=1"
                                                        + " WHERE tenant_id='team'");
                                        throw new IllegalStateException(
                                                "fixture business rollback");
                                    }));
            assertEquals(
                    429,
                    assertThrows(
                                    ScimProtocol.Invalid.class,
                                    () -> limiter.admit("team", ScimUsersTest.HEADERS))
                            .status);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        limiter.admit("team", ScimUsersTest.HEADERS);
                                        return null;
                                    }));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void databaseTimeExpiresTheWindowAndClockRollbackCannotRefillIt(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var limiter = limiter(f, s, 2);
            long at = f.store.now();
            f.db.update(
                    "UPDATE agent_tenant_policy SET scim_mutation_window=?,scim_mutation_attempts=2"
                            + " WHERE tenant_id='team'",
                    at + 60000);
            assertEquals(
                    429,
                    assertThrows(
                                    ScimProtocol.Invalid.class,
                                    () -> limiter.admit("team", ScimUsersTest.HEADERS))
                            .status);
            assertEquals(
                    at + 60000,
                    f.db.queryForObject(
                            "SELECT scim_mutation_window FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Long.class));
            f.db.update(
                    "UPDATE agent_tenant_policy SET scim_mutation_window=? WHERE tenant_id='team'",
                    at - 60001);
            limiter.admit("team", ScimUsersTest.HEADERS);
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Integer.class));
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT scim_mutation_window FROM agent_tenant_policy WHERE"
                                            + " tenant_id='team'",
                                    Long.class)
                            >= at);
            f.db.update(
                    "UPDATE agent_tenant_policy SET scim_mutation_attempts=-1 WHERE"
                            + " tenant_id='team'");
            assertThrows(
                    IllegalStateException.class,
                    () -> limiter.admit("team", ScimUsersTest.HEADERS));
            assertEquals(
                    -1,
                    f.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationAddsZeroBudgetsWithoutChangingExistingPolicyOrLogin(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider()) {
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .cleanDisabled(false)
                    .load()
                    .clean();
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .target("30")
                    .load()
                    .migrate();
            try (var s = new OidcLoginTest.Setup(f, p)) {
                s.bind("alice", "subject-alice");
                var token = s.token(s.finish(p.begin(s.first, "team", null)));
                var before =
                        f.db.queryForMap(
                                "SELECT * FROM agent_tenant_policy WHERE tenant_id='team'");
                var upgrade =
                        org.flywaydb.core.Flyway.configure()
                                .dataSource(f.db.getDataSource())
                                .load();
                int pending = upgrade.info().pending().length;
                assertTrue(pending > 0);
                assertEquals(pending, upgrade.migrate().migrationsExecuted);
                var upgraded =
                        f.db.queryForMap(
                                "SELECT * FROM agent_tenant_policy WHERE tenant_id='team'");
                assertEquals(0L, upgraded.remove("scim_mutation_window"));
                assertEquals(0, upgraded.remove("scim_mutation_attempts"));
                assertEquals(before, upgraded);
                assertNotNull(s.identity(token));
                limiter(f, s, 1).admit("team", ScimUsersTest.HEADERS);
                assertNotNull(s.identity(token));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void wrongCredentialsNeverAllocateOrChargeAnotherTenant(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var limiter = limiter(f, s, 2);
            var before = f.db.queryForList("SELECT * FROM agent_tenant_policy");
            assertEquals(
                    401,
                    assertThrows(
                                    ScimAccess.Rejected.class,
                                    () -> limiter.admit("other", ScimUsersTest.HEADERS))
                            .status);
            assertEquals(
                    401,
                    assertThrows(
                                    ScimAccess.Rejected.class,
                                    () -> limiter.admit("unknown", ScimUsersTest.HEADERS))
                            .status);
            assertEquals(before, f.db.queryForList("SELECT * FROM agent_tenant_policy"));
        }
    }
}
