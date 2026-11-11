package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.ScimAccess;
import org.streamagent.domain.security.ScimProtocol;
import org.streamagent.domain.security.ScimSettings;
import org.streamagent.domain.security.ScimUsers;
import org.streamagent.domain.security.UserLogins;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ScimUsersTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final String KEY = "s".repeat(43);
    static final List<String> HEADERS = List.of("Bearer " + KEY);

    static ScimUsers service(DurableStoreTest.Fixture f, OidcLoginTest.Setup s) throws Exception {
        var access =
                new ScimAccess(
                        new ScimSettings(
                                true,
                                List.of(
                                        new ScimSettings.Tenant(
                                                "team",
                                                Set.of(OidcLoginTest.hash(KEY)),
                                                Set.of("member")))),
                        s.logins.settings(),
                        s.settings);
        return new ScimUsers(
                access,
                s.logins,
                s.base.organization.org,
                s.base.organization.base.governance,
                f.db,
                f.store,
                s.base.organization.base.audit);
    }

    static ScimUsers.Draft draft(boolean active) {
        return new ScimUsers.Draft("Alice", "Alice", "directory-alice", active, "subject-alice");
    }

    static String principal(DurableStoreTest.Fixture f, String id) {
        return f.db.queryForObject(
                "SELECT user_id FROM agent_scim_user WHERE resource_id=?", String.class, id);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void createsSsoOnlyAccountsAndDeactivationRevokesLoginAndActiveWork(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var created = service.create("team", HEADERS, draft(true));
            var account = s.logins.account("team", principal(f, created.id()));
            assertEquals("alice", created.userName());
            assertFalse(account.hasPassword());
            assertEquals(
                    Set.of("member"),
                    s.base.organization.org.member("team", account.userId()).roleIds());
            assertThrows(
                    UserLogins.Rejected.class,
                    () ->
                            s.logins.password(
                                    "team", "alice", UserLoginsTest.PASSWORD, "fixture", null));
            var token = s.token(s.finish(p.begin(s.first, "team", null)));
            var identity = s.identity(token);
            var c = f.store.create("scim-active", identity);
            var binding = s.base.organization.base.attach(c);
            var accepted =
                    f.store.accept(binding, DurableStoreTest.command(1, "running"), identity);
            var disabled =
                    service.replace(
                            "team", HEADERS, created.id(), created.revision(), draft(false));
            assertFalse(disabled.active());
            assertThrows(Exception.class, () -> s.identity(token));
            assertFalse(f.store.owns(binding));
            assertEquals("CANCELLED", f.store.run(accepted.runId()).status());
            var enabled =
                    service.replace(
                            "team", HEADERS, created.id(), disabled.revision(), draft(true));
            assertTrue(enabled.active());
            assertThrows(Exception.class, () -> s.identity(token));
            assertNotNull(s.identity(s.token(s.finish(p.begin(s.first, "team", null)))));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void deletionKeepsOldHistoryPrivateAndRecreationAllocatesANewPrincipal(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var old = service.create("team", HEADERS, draft(true));
            String oldUser = principal(f, old.id());
            var token = s.token(s.finish(p.begin(s.first, "team", null)));
            var c = f.store.create("old-history", s.identity(token));
            service.delete("team", HEADERS, old.id(), old.revision());
            assertEquals(
                    404,
                    assertThrows(
                                    ScimUsers.Rejected.class,
                                    () -> service.get("team", HEADERS, old.id()))
                            .status);
            var recreated = service.create("team", HEADERS, draft(true));
            assertNotEquals(old.id(), recreated.id());
            assertNotEquals(oldUser, principal(f, recreated.id()));
            assertFalse(s.logins.account("team", oldUser).enabled());
            assertEquals(
                    oldUser,
                    f.db.queryForObject(
                            "SELECT user_id FROM agent_session WHERE session_id=?",
                            String.class,
                            c.session_id()));
            var fresh = s.identity(s.token(s.finish(p.begin(s.first, "team", null))));
            assertThrows(
                    Exception.class,
                    () ->
                            s.base.organization.base.security.requireCaller(
                                    c.session_id(), fresh, "runs:read", true));
            assertThrows(Exception.class, () -> s.identity(token));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void uniquenessNeverAdoptsManualAccountsAndFailuresLeaveNoOrphans(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var manual = s.bind("alice", "subject-alice");
            assertThrows(
                    UserLogins.Conflict.class, () -> service.create("team", HEADERS, draft(true)));
            assertThrows(
                    UserLogins.Conflict.class,
                    () ->
                            service.create(
                                    "team",
                                    HEADERS,
                                    new ScimUsers.Draft(
                                            "other", "Other", "other", true, "subject-alice")));
            assertEquals(
                    0, f.db.queryForObject("SELECT COUNT(*) FROM agent_scim_user", Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Integer.class));
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_org_member", Integer.class));
            assertTrue(s.logins.account("team", manual.userId()).hasPassword());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void externalIdsVersionsAndImmutableSubjectsAreEnforced(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var old = service.create("team", HEADERS, draft(true));
            assertNotNull(
                    service.create(
                            "team",
                            HEADERS,
                            new ScimUsers.Draft(
                                    "bob", "Bob", "directory-alice", true, "subject-bob")));
            assertEquals(
                    400,
                    assertThrows(
                                    ScimUsers.Rejected.class,
                                    () ->
                                            service.replace(
                                                    "team",
                                                    HEADERS,
                                                    old.id(),
                                                    old.revision(),
                                                    new ScimUsers.Draft(
                                                            "alice",
                                                            "Alice",
                                                            "directory-alice",
                                                            true,
                                                            "other-subject")))
                            .status);
            var changed =
                    service.replace(
                            "team",
                            HEADERS,
                            old.id(),
                            old.revision(),
                            new ScimUsers.Draft(
                                    "alice-new",
                                    "New name",
                                    "new-external",
                                    false,
                                    "subject-alice"));
            assertEquals("alice-new", changed.userName());
            assertEquals("New name", changed.displayName());
            assertEquals("new-external", changed.externalId());
            assertEquals(
                    412,
                    assertThrows(
                                    ScimUsers.Rejected.class,
                                    () -> service.delete("team", HEADERS, old.id(), old.revision()))
                            .status);
            assertEquals(changed, service.get("team", HEADERS, old.id()));
            assertEquals(
                    401,
                    assertThrows(
                                    ScimAccess.Rejected.class,
                                    () -> service.get("other", HEADERS, old.id()))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void administratorInterventionBreaksOwnershipInsteadOfBeingOverwritten(String backend)
            throws Exception {
        for (String intervention :
                List.of("binding", "member", "password", "admin", "protected-role"))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var p = new OidcLoginTest.Provider();
                    var s = new OidcLoginTest.Setup(f, p)) {
                var service = service(f, s);
                var created = service.create("team", HEADERS, draft(true));
                String user = principal(f, created.id());
                var account = s.logins.account("team", user);
                switch (intervention) {
                    case "binding" ->
                            s.logins.updateOidcBinding(
                                    "team",
                                    user,
                                    new UserLogins.OidcBindingUpdate(
                                            account.revision(), "manual-subject"),
                                    "admin");
                    case "member" -> {
                        var member = s.base.organization.org.member("team", user);
                        s.base.organization.org.updateMember(
                                "team",
                                new OrganizationAccess.Member(
                                        user,
                                        member.revision(),
                                        "Manual",
                                        false,
                                        member.roleIds(),
                                        0),
                                "admin");
                    }
                    case "password" ->
                            s.logins.resetPassword(
                                    "team",
                                    user,
                                    new UserLogins.Password(
                                            UserLoginsTest.PASSWORD, true, account.revision()),
                                    "admin");
                    case "admin", "protected-role" -> {
                        String admin = user;
                        if (intervention.equals("protected-role"))
                            admin = s.bind("administrator", "subject-admin").userId();
                        f.db.update(
                                "INSERT INTO"
                                    + " agent_tenant_admin(tenant_id,user_id,revision,enabled,capabilities_json,permissions_json,allowed_agents_json,updated_at)"
                                    + " VALUES('team',?,1,0,'[]','[]','[]',?)",
                                admin,
                                f.store.now());
                    }
                }
                assertEquals(
                        409,
                        assertThrows(
                                        ScimUsers.Rejected.class,
                                        () ->
                                                service.replace(
                                                        "team",
                                                        HEADERS,
                                                        created.id(),
                                                        created.revision(),
                                                        draft(false)),
                                        intervention)
                                .status);
                assertEquals(
                        409,
                        assertThrows(
                                        ScimUsers.Rejected.class,
                                        () ->
                                                service.delete(
                                                        "team",
                                                        HEADERS,
                                                        created.id(),
                                                        created.revision()),
                                        intervention)
                                .status);
                assertEquals(0, service.list("team", HEADERS, null, 1, 100).total(), intervention);
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void auditingFailureRollsBackCreationAndDeactivationIncludingLoginRevocation(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var original = s.base.organization.base.audit;
            var failing = org.mockito.Mockito.spy(original);
            org.mockito.Mockito.doThrow(new IllegalStateException("fixture"))
                    .when(failing)
                    .record(
                            org.mockito.ArgumentMatchers.eq("scim"),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.startsWith("scim_user_"),
                            org.mockito.ArgumentMatchers.anyMap());
            ReflectionTestUtils.setField(service, "audit", failing);
            assertThrows(
                    IllegalStateException.class,
                    () -> service.create("team", HEADERS, draft(true)));
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Integer.class));
            assertEquals(
                    0, f.db.queryForObject("SELECT COUNT(*) FROM agent_scim_user", Integer.class));
            ReflectionTestUtils.setField(service, "audit", original);
            var created = service.create("team", HEADERS, draft(true));
            var token = s.token(s.finish(p.begin(s.first, "team", null)));
            var before = f.db.queryForList("SELECT * FROM agent_tenant_policy");
            ReflectionTestUtils.setField(service, "audit", failing);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            service.replace(
                                    "team",
                                    HEADERS,
                                    created.id(),
                                    created.revision(),
                                    draft(false)));
            assertEquals(before, f.db.queryForList("SELECT * FROM agent_tenant_policy"));
            assertNotNull(s.identity(token));
            ReflectionTestUtils.setField(service, "audit", original);
            assertEquals(created, service.get("team", HEADERS, created.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void deleteAuditFailureKeepsNamespaceBindingAndLoginIntact(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var created = service.create("team", HEADERS, draft(true));
            var token = s.token(s.finish(p.begin(s.first, "team", null)));
            var before = new HashMap<String, List<Map<String, Object>>>();
            for (String table :
                    List.of(
                            "agent_user_account",
                            "agent_oidc_binding",
                            "agent_scim_user",
                            "agent_tenant_policy",
                            "agent_login_session",
                            "agent_admin_audit"))
                before.put(table, f.db.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
            var failing = org.mockito.Mockito.spy(s.base.organization.base.audit);
            org.mockito.Mockito.doThrow(new IllegalStateException("fixture delete audit failure"))
                    .when(failing)
                    .record(
                            org.mockito.ArgumentMatchers.eq("scim"),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.eq("scim_user_deleted"),
                            org.mockito.ArgumentMatchers.anyMap());
            ReflectionTestUtils.setField(service, "audit", failing);
            assertThrows(
                    IllegalStateException.class,
                    () -> service.delete("team", HEADERS, created.id(), created.revision()));
            for (var entry : before.entrySet())
                assertEquals(
                        entry.getValue(),
                        f.db.queryForList("SELECT * FROM " + entry.getKey() + " ORDER BY 1"));
            assertNotNull(s.identity(token));
            assertEquals(created, service.get("team", HEADERS, created.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentCreationAndConditionalUpdatesHaveOneWinner(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var service = service(f, s);
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<Object>>();
            for (int i = 0; i < 2; i++)
                results.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    try {
                                        return service.create("team", HEADERS, draft(true));
                                    } catch (UserLogins.Conflict conflict) {
                                        return conflict;
                                    } catch (ScimUsers.Rejected rejected) {
                                        assertEquals(409, rejected.status);
                                        assertEquals("uniqueness", rejected.code);
                                        return rejected;
                                    }
                                }));
            start.countDown();
            var values = new ArrayList<Object>();
            for (var result : results) values.add(result.get(10, TimeUnit.SECONDS));
            assertEquals(1, values.stream().filter(ScimUsers.User.class::isInstance).count());
            assertEquals(
                    1,
                    values.stream()
                            .filter(
                                    v ->
                                            v instanceof UserLogins.Conflict
                                                    || v instanceof ScimUsers.Rejected)
                            .count());
            var created =
                    (ScimUsers.User)
                            values.stream()
                                    .filter(ScimUsers.User.class::isInstance)
                                    .findFirst()
                                    .orElseThrow();
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_scim_user", Integer.class));
            var updateStart = new CountDownLatch(1);
            results.clear();
            for (boolean active : List.of(false, true))
                results.add(
                        threads.submit(
                                () -> {
                                    updateStart.await();
                                    try {
                                        return service.replace(
                                                "team",
                                                HEADERS,
                                                created.id(),
                                                created.revision(),
                                                draft(active));
                                    } catch (ScimUsers.Rejected rejected) {
                                        return rejected;
                                    }
                                }));
            updateStart.countDown();
            values.clear();
            for (var result : results) values.add(result.get(10, TimeUnit.SECONDS));
            assertEquals(1, values.stream().filter(ScimUsers.User.class::isInstance).count());
            var rejected =
                    (ScimUsers.Rejected)
                            values.stream()
                                    .filter(ScimUsers.Rejected.class::isInstance)
                                    .findFirst()
                                    .orElseThrow();
            assertEquals(412, rejected.status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationAddsEmptyOwnershipInventoryWithoutChangingExistingIdentities(String backend)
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
                    .target("28")
                    .load()
                    .migrate();
            try (var s = new OidcLoginTest.Setup(f, p)) {
                s.bind("alice", "subject-alice");
                var token = s.token(s.finish(p.begin(s.first, "team", null)));
                var before = new HashMap<String, List<Map<String, Object>>>();
                for (String table :
                        List.of(
                                "agent_user_account",
                                "agent_oidc_binding",
                                "agent_login_session",
                                "agent_org_member",
                                "agent_tenant_policy"))
                    before.put(table, f.db.queryForList("SELECT * FROM " + table));
                migratePending(f);
                for (var entry : before.entrySet()) {
                    var upgraded = f.db.queryForList("SELECT * FROM " + entry.getKey());
                    if (entry.getKey().equals("agent_tenant_policy"))
                        for (var row : upgraded) {
                            assertEquals(0L, row.remove("scim_mutation_window"));
                            assertEquals(0, row.remove("scim_mutation_attempts"));
                        }
                    assertEquals(entry.getValue(), upgraded);
                }
                assertEquals(
                        0,
                        f.db.queryForObject("SELECT COUNT(*) FROM agent_scim_user", Integer.class));
                assertNotNull(s.identity(token));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void listingCapsPagesAndPreservesClientControlledDuplicateExternalIds(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            for (int i = 0; i < 103; i++)
                service.create(
                        "team",
                        HEADERS,
                        new ScimUsers.Draft(
                                "user" + i,
                                "User " + i,
                                "shared-directory-id",
                                true,
                                "subject-" + i));
            var page =
                    service.list("team", HEADERS, "externalId eq \"shared-directory-id\"", 0, 1000);
            assertEquals(103, page.total());
            assertEquals(1, page.startIndex());
            assertEquals(100, page.users().size());
            assertEquals(3, service.list("team", HEADERS, null, 101, 100).users().size());
            assertEquals(0, service.list("team", HEADERS, null, 1, -1).users().size());
            assertEquals(
                    1, service.list("team", HEADERS, "userName eq \"UsEr10\"", 1, 100).total());
            assertEquals(
                    0,
                    service.list("team", HEADERS, "userName eq \"' OR 1=1 --\"", 1, 100).total());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v30RemovesExternalIdUniquenessWithoutChangingOwnedResources(String backend)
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
                    .target("29")
                    .load()
                    .migrate();
            try (var s = new OidcLoginTest.Setup(f, p)) {
                var service = service(f, s);
                service.create("team", HEADERS, draft(true));
                var before = f.db.queryForList("SELECT * FROM agent_scim_user");
                migratePending(f);
                assertEquals(before, f.db.queryForList("SELECT * FROM agent_scim_user"));
                service.create(
                        "team",
                        HEADERS,
                        new ScimUsers.Draft("bob", "Bob", "directory-alice", true, "subject-bob"));
                assertEquals(
                        2,
                        service.list("team", HEADERS, "externalId eq \"directory-alice\"", 1, 100)
                                .total());
            }
        }
    }

    private static void migratePending(DurableStoreTest.Fixture fixture) {
        var flyway =
                org.flywaydb.core.Flyway.configure().dataSource(fixture.db.getDataSource()).load();
        int pending = flyway.info().pending().length;
        assertTrue(pending > 0);
        assertEquals(pending, flyway.migrate().migrationsExecuted);
        assertEquals(0, flyway.info().pending().length);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void compositeFiltersRespectPrecedencePresenceExactStringsAndDatePrecision(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            var alice =
                    service.create(
                            "team",
                            HEADERS,
                            new ScimUsers.Draft(
                                    "alice", "Alice", "Case%_\\data ", true, "subject-alice"));
            var bob =
                    service.create(
                            "team",
                            HEADERS,
                            new ScimUsers.Draft("bob", "Bob", null, false, "subject-bob"));
            var charlie =
                    service.create(
                            "team",
                            HEADERS,
                            new ScimUsers.Draft(
                                    "charlie",
                                    "Charlie",
                                    "case%_\\data ",
                                    true,
                                    "subject-charlie"));
            var delta =
                    service.create(
                            "team",
                            HEADERS,
                            new ScimUsers.Draft("delta", "Delta", "org-B", true, "subject-delta"));
            int time = 1000;
            for (var user : List.of(alice, bob, charlie, delta)) {
                f.db.update(
                        "UPDATE agent_scim_user SET created_at=?,updated_at=? WHERE resource_id=?",
                        time,
                        time + 1000,
                        user.id());
                time += 1000;
            }
            s.base.organization.organization("other", true);
            s.base.organization.role("other", "member", UserAccessPolicyTest.FULL, null);
            String otherKey = "o".repeat(43);
            var otherAccess =
                    new ScimAccess(
                            new ScimSettings(
                                    true,
                                    List.of(
                                            new ScimSettings.Tenant(
                                                    "other",
                                                    Set.of(OidcLoginTest.hash(otherKey)),
                                                    Set.of("member")))),
                            s.logins.settings(),
                            s.settings);
            var otherService =
                    new ScimUsers(
                            otherAccess,
                            s.logins,
                            s.base.organization.org,
                            s.base.organization.base.governance,
                            f.db,
                            f.store,
                            s.base.organization.base.audit);
            otherService.create(
                    "other",
                    List.of("Bearer " + otherKey),
                    new ScimUsers.Draft("foreign", "Foreign", null, true, "subject-foreign"));
            assertEquals(4, names(service, "active eq true or active eq false").size());
            assertEquals(
                    List.of("alice"),
                    names(
                            service,
                            "userName eq \"alice\" or userName eq \"bob\" and active eq true"));
            assertEquals(
                    List.of("bob"),
                    names(
                            service,
                            "(userName eq \"alice\" or userName eq \"bob\") and active eq false"));
            assertEquals(List.of("bob"), names(service, "not (active eq true)"));
            assertEquals(List.of("bob"), names(service, "not (externalId pr)"));
            assertEquals(List.of("bob"), names(service, "externalId eq null"));
            assertEquals(4, names(service, "active pr").size());
            assertEquals(3, names(service, "externalId ne \"org-B\"").size());
            assertEquals(List.of("alice"), names(service, "externalId sw \"Case%_\""));
            assertEquals(List.of("alice", "charlie"), names(service, "externalId co \"%\""));
            assertEquals(List.of("alice", "charlie"), names(service, "externalId ew \"data \""));
            assertTrue(names(service, "externalId ew \"data\"").isEmpty());
            assertTrue(names(service, "userName eq \"alice \"").isEmpty());
            assertTrue(names(service, "externalId eq \"Case%_\\\\data\"").isEmpty());
            assertEquals(
                    List.of("alice"), names(service, ScimProtocol.USER + ":userName sw \"AL\""));
            assertEquals(
                    List.of("alice"),
                    names(service, ScimProtocol.OIDC + ":subject eq \"subject-alice\""));
            assertEquals(
                    List.of("charlie", "delta"),
                    names(service, "meta.created gt \"1970-01-01T00:00:02Z\""));
            assertEquals(
                    List.of("alice", "bob"),
                    names(service, "meta.created le \"1970-01-01T00:00:02.000000001Z\""));
            assertEquals(
                    List.of("charlie", "delta"),
                    names(service, "meta.created ge \"1970-01-01T00:00:02.000000001Z\""));
            assertTrue(
                    names(service, "meta.created eq \"1970-01-01T00:00:02.000000001Z\"").isEmpty());
            assertEquals(
                    List.of("bob"),
                    names(service, "meta.created eq \"1970-01-01T01:00:02+01:00\""));
            service.delete("team", HEADERS, charlie.id(), charlie.revision());
            var account = s.logins.account("team", principal(f, delta.id()));
            s.logins.update("team", account.userId(), account.revision(), "Manual", true, "admin");
            assertEquals(
                    List.of("alice", "bob"),
                    names(service, "active eq true or not (active eq true)"));
        }
    }

    static List<String> names(ScimUsers service, String filter) {
        return service.list("team", HEADERS, filter, 1, 100).users().stream()
                .map(ScimUsers.User::userName)
                .sorted()
                .toList();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unicodeSubstringsAndSuffixesPreserveCaseCodePointsAndTrailingSpaces(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            var service = service(f, s);
            service.create(
                    "team",
                    HEADERS,
                    new ScimUsers.Draft(
                            "unicode-user", "Unicode", "É😀尾 ", true, "subject-unicode"));
            for (String expression :
                    List.of(
                            "externalId co \"É\"",
                            "externalId co \"😀\"",
                            "externalId sw \"É😀\"",
                            "externalId ew \"😀尾 \"",
                            "externalId eq \"É😀尾 \""))
                assertEquals(List.of("unicode-user"), names(service, expression));
            for (String expression :
                    List.of(
                            "externalId co \"é\"",
                            "externalId co \"E\"",
                            "externalId ew \"尾\"",
                            "externalId eq \"É😀尾\""))
                assertTrue(names(service, expression).isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void pendingSsoCannotSurviveSynchronizedDisableAndReenable(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var service = service(f, s);
            var created = service.create("team", HEADERS, draft(true));
            var attempt = p.begin(s.first, "team", null);
            p.exchangeEntered = new CountDownLatch(1);
            p.exchangeRelease = new CountDownLatch(1);
            var pending = threads.submit(() -> s.finish(attempt));
            try {
                assertTrue(p.exchangeEntered.await(5, TimeUnit.SECONDS));
                var disabled =
                        service.replace(
                                "team", HEADERS, created.id(), created.revision(), draft(false));
                service.replace("team", HEADERS, created.id(), disabled.revision(), draft(true));
            } finally {
                p.exchangeRelease.countDown();
            }
            var failure =
                    assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
            assertInstanceOf(UserLogins.Rejected.class, failure.getCause());
            p.exchangeEntered = null;
            assertNotNull(s.identity(s.token(s.finish(p.begin(s.first, "team", null)))));
        }
    }
}
