package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.ScimAccess;
import org.streamagent.domain.security.ScimSettings;
import org.streamagent.domain.security.ScimUsers;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

class ScimReadConcurrencyTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @MethodSource("databases")
    void pausedDirectoryReadCannotBlockDisableAndReturnsOneConsistentSnapshot(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var writer = ScimUsersTest.service(f, s);
            var reader = ScimUsersTest.service(f, s);
            var alice = writer.create("team", ScimUsersTest.HEADERS, ScimUsersTest.draft(true));
            var token = s.token(s.finish(p.begin(s.first, "team", null)));
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var once = new AtomicBoolean();
            var counted = spy(f.db);
            Runnable pause =
                    () -> {
                        if (once.compareAndSet(false, true)) {
                            entered.countDown();
                            try {
                                assertTrue(release.await(10, TimeUnit.SECONDS));
                            } catch (InterruptedException failure) {
                                throw new IllegalStateException(failure);
                            }
                        }
                    };
            doAnswer(
                            call -> {
                                var total = call.callRealMethod();
                                pause.run();
                                return total;
                            })
                    .when(counted)
                    .queryForObject(
                            startsWith("SELECT COUNT(*)"), eq(Long.class), any(Object[].class));
            doAnswer(
                            call -> {
                                String sql = call.getArgument(0);
                                RowMapper<Object> mapper = call.getArgument(1);
                                Object[] args = (Object[]) call.getRawArguments()[2];
                                return f.db.query(
                                        sql,
                                        (result, index) -> {
                                            var row = mapper.mapRow(result, index);
                                            if (sql.contains("FROM agent_scim_user u JOIN"))
                                                pause.run();
                                            return row;
                                        },
                                        args);
                            })
                    .when(counted)
                    .query(anyString(), any(RowMapper.class), any(Object[].class));
            ReflectionTestUtils.setField(reader, "db", counted);
            var pending =
                    threads.submit(() -> reader.list("team", ScimUsersTest.HEADERS, null, 1, 100));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var changed =
                        threads.submit(
                                () -> {
                                    var disabled =
                                            writer.replace(
                                                    "team",
                                                    ScimUsersTest.HEADERS,
                                                    alice.id(),
                                                    alice.revision(),
                                                    ScimUsersTest.draft(false));
                                    writer.create(
                                            "team",
                                            ScimUsersTest.HEADERS,
                                            new ScimUsers.Draft(
                                                    "bob", "Bob", null, true, "subject-bob"));
                                    return disabled;
                                });
                assertFalse(
                        changed.get(3, TimeUnit.SECONDS).active(),
                        "directory reads must not hold the tenant write lock");
                assertThrows(Exception.class, () -> s.identity(token));
            } finally {
                release.countDown();
            }
            var snapshot = pending.get(5, TimeUnit.SECONDS);
            assertEquals(1, snapshot.total());
            assertEquals(1, snapshot.users().size());
            assertEquals("alice", snapshot.users().getFirst().userName());
            assertTrue(snapshot.users().getFirst().active());
            var current = reader.list("team", ScimUsersTest.HEADERS, null, 1, 100);
            assertEquals(2, current.total());
            assertEquals(2, current.users().size());
            assertFalse(
                    current.users().stream()
                            .filter(u -> u.userName().equals("alice"))
                            .findFirst()
                            .orElseThrow()
                            .active());
            assertEquals(
                    412,
                    assertThrows(
                                    ScimUsers.Rejected.class,
                                    () ->
                                            writer.replace(
                                                    "team",
                                                    ScimUsersTest.HEADERS,
                                                    alice.id(),
                                                    snapshot.users().getFirst().revision(),
                                                    ScimUsersTest.draft(true)))
                            .status);
            assertThrows(Exception.class, () -> s.identity(token));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void listingCannotReuseAnOuterWriteTransactionOrCreatePolicyRows(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = ScimUsersTest.service(f, s);
            var policies = f.db.queryForList("SELECT * FROM agent_tenant_policy");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () ->
                                            service.list(
                                                    "team", ScimUsersTest.HEADERS, null, 1, 100)));
            assertEquals(policies, f.db.queryForList("SELECT * FROM agent_tenant_policy"));
            String key = "u".repeat(43);
            var access =
                    new ScimAccess(
                            new ScimSettings(
                                    true,
                                    List.of(
                                            new ScimSettings.Tenant(
                                                    "unprovisioned",
                                                    Set.of(OidcLoginTest.hash(key)),
                                                    Set.of("member")))),
                            s.logins.settings(),
                            s.settings);
            var reader =
                    new ScimUsers(
                            access,
                            s.logins,
                            s.base.organization.org,
                            s.base.organization.base.governance,
                            f.db,
                            f.store,
                            s.base.organization.base.audit);
            var page = reader.list("unprovisioned", List.of("Bearer " + key), null, 1, 100);
            assertEquals(0, page.total());
            assertTrue(page.users().isEmpty());
            assertEquals(policies, f.db.queryForList("SELECT * FROM agent_tenant_policy"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void boundedPageJoinsKeepTenantScopeEvenWhenResourceIdentifiersCollide(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = ScimUsersTest.service(f, s);
            var alice = service.create("team", ScimUsersTest.HEADERS, ScimUsersTest.draft(true));
            s.base.organization.organization("other", true);
            s.base.organization.role("other", "member", UserAccessPolicyTest.FULL, null);
            String key = "o".repeat(43);
            var access =
                    new ScimAccess(
                            new ScimSettings(
                                    true,
                                    List.of(
                                            new ScimSettings.Tenant(
                                                    "other",
                                                    Set.of(OidcLoginTest.hash(key)),
                                                    Set.of("member")))),
                            s.logins.settings(),
                            s.settings);
            var other =
                    new ScimUsers(
                            access,
                            s.logins,
                            s.base.organization.org,
                            s.base.organization.base.governance,
                            f.db,
                            f.store,
                            s.base.organization.base.audit);
            var bob =
                    other.create(
                            "other",
                            List.of("Bearer " + key),
                            new ScimUsers.Draft("bob", "Bob", null, true, "subject-bob"));
            f.db.update(
                    "UPDATE agent_scim_user SET resource_id=? WHERE tenant_id='other' AND"
                            + " resource_id=?",
                    alice.id(),
                    bob.id());
            var team = service.list("team", ScimUsersTest.HEADERS, "active pr", 1, 100);
            assertEquals(1, team.total());
            assertEquals(
                    List.of("alice"), team.users().stream().map(ScimUsers.User::userName).toList());
            var foreign = other.list("other", List.of("Bearer " + key), null, 1, 100);
            assertEquals(1, foreign.total());
            assertEquals(
                    List.of("bob"),
                    foreign.users().stream().map(ScimUsers.User::userName).toList());
            var countOnly = service.list("team", ScimUsersTest.HEADERS, null, 1, 0);
            assertEquals(1, countOnly.total());
            assertTrue(countOnly.users().isEmpty());
            var beyond = service.list("team", ScimUsersTest.HEADERS, null, 2, 100);
            assertEquals(1, beyond.total());
            assertTrue(beyond.users().isEmpty());
        }
    }
}
