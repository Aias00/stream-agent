package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.CredentialHasher;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.UserLoginSettings;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class UserLoginsTest {
    @ParameterizedTest
    @MethodSource("databases")
    void accountLoginCapacityIsSharedAndCanBeReleasedWithoutEvictingExistingLogins(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f, 64, 2);
            s.create("alice", false);
            s.create("bob", false);
            var first = s.login("alice");
            String session = s.logins.cookie(first.cookie()).id();
            for (boolean retiredProvider : List.of(false, true))
                f.db.update(
                        "INSERT INTO"
                            + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source,provider_key,subject_hash)"
                            + " SELECT"
                            + " ?,?,csrf_token,tenant_id,user_id,?,0,expires_at,created_at,?,?,?"
                            + " FROM agent_login_session WHERE session_id=?",
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString().replace("-", "")
                                + UUID.randomUUID().toString().replace("-", ""),
                        retiredProvider ? 1 : 0,
                        retiredProvider ? "oidc" : "password",
                        retiredProvider ? "retired" : null,
                        retiredProvider ? "retired" : null,
                        session);
            var gate = new CountDownLatch(1);
            var jobs = new ArrayList<Future<UserLogins.Issued>>();
            for (var node : List.of(s.logins, s.second))
                jobs.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return node.password(
                                                "team",
                                                "alice",
                                                PASSWORD,
                                                "capacity-address",
                                                null);
                                    } catch (UserLogins.Rejected ex) {
                                        assertEquals(429, ex.status);
                                        assertEquals("login_session_limit", ex.code);
                                        return null;
                                    }
                                }));
            gate.countDown();
            UserLogins.Issued winner = null;
            int wins = 0;
            for (var job : jobs) {
                var issued = job.get(15, TimeUnit.SECONDS);
                if (issued != null) {
                    winner = issued;
                    wins++;
                }
            }
            assertEquals(1, wins);
            assertNotNull(winner);
            assertNotNull(s.identity(first));
            assertNotNull(s.identity(winner));
            assertNotNull(s.identity(s.login("bob")));
            assertEquals(
                    "login_session_limit",
                    assertThrows(UserLogins.Rejected.class, () -> s.login("alice")).code);
            s.logins.revokeSession(
                    first.cookie(),
                    s.csrf(first),
                    (String) first.body().get("accountKey"),
                    s.logins.cookie(winner.cookie()).id());
            var replacement = s.login("alice");
            assertNotNull(s.identity(replacement));
            assertNotNull(s.identity(first));
            f.db.update(
                    "UPDATE agent_login_session SET expires_at=1 WHERE session_id=?",
                    s.logins.cookie(replacement.cookie()).id());
            assertNotNull(s.identity(s.login("alice")));
        }
    }

    @org.junit.jupiter.api.Test
    void activeSessionCapacityHasValidatedDefaultsAndBounds() {
        assertEquals(32, new UserLoginSettings().maxActiveSessions());
        for (int invalid : new int[] {-1, 0, 1025})
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new UserLoginSettings(
                                    false, false, "", 30000, 60000, 4, 12, 120, 64, invalid));
        assertEquals(
                1,
                new UserLoginSettings(false, false, "", 30000, 60000, 4, 12, 120, 64, 1)
                        .maxActiveSessions());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void refreshThatPassedPreflightCannotIssueAfterDisableAndReenable(String backend)
            throws Exception {
        for (boolean wholeOrganization : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var s = new Setup(f);
                var account = s.create("alice", false);
                var login = s.login("alice");
                var checked = new CountDownLatch(1);
                var resume = new CountDownLatch(1);
                var node = org.mockito.Mockito.spy(s.second);
                org.mockito.Mockito.doAnswer(
                                call -> {
                                    var session = call.callRealMethod();
                                    checked.countDown();
                                    assertTrue(resume.await(15, TimeUnit.SECONDS));
                                    return session;
                                })
                        .when(node)
                        .cookie(org.mockito.ArgumentMatchers.anyString());
                var refresh =
                        pool.submit(
                                () ->
                                        node.token(
                                                login.cookie(),
                                                s.csrf(login),
                                                (String) login.body().get("accountKey")));
                try {
                    assertTrue(checked.await(10, TimeUnit.SECONDS));
                    if (wholeOrganization) {
                        var org = s.organization.org.organization("team");
                        var disabled =
                                s.organization.org.update(
                                        new OrganizationAccess.Organization(
                                                "team", org.revision(), org.name(), true, false, 0),
                                        "admin");
                        s.organization.org.update(
                                new OrganizationAccess.Organization(
                                        "team", disabled.revision(), org.name(), true, true, 0),
                                "admin");
                    } else {
                        var member = s.organization.org.member("team", account.userId());
                        var disabled =
                                s.organization.org.updateMember(
                                        "team",
                                        new OrganizationAccess.Member(
                                                member.userId(),
                                                member.revision(),
                                                member.displayName(),
                                                false,
                                                member.roleIds(),
                                                0),
                                        "admin");
                        s.organization.org.updateMember(
                                "team",
                                new OrganizationAccess.Member(
                                        member.userId(),
                                        disabled.revision(),
                                        member.displayName(),
                                        true,
                                        member.roleIds(),
                                        0),
                                "admin");
                    }
                } finally {
                    resume.countDown();
                }
                var failure =
                        assertThrows(
                                ExecutionException.class, () -> refresh.get(10, TimeUnit.SECONDS));
                assertInstanceOf(UserLogins.Rejected.class, failure.getCause());
                assertEquals(401, ((UserLogins.Rejected) failure.getCause()).status);
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_login_token", Integer.class));
                assertThrows(DurableStore.ProtocolException.class, () -> s.identity(login));
                assertNotNull(s.identity(s.login("alice")));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void reenablingLegacyDisabledStateRevokesPreviouslyUnrevokedLogins(String backend) {
        for (boolean wholeOrganization : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend)) {
                var s = new Setup(f);
                var account = s.create("alice", false);
                s.create("bob", false);
                var old = s.login("alice");
                var bob = s.login("bob");
                // Reproduce a persisted disable made by a version that only fenced work.
                if (wholeOrganization) {
                    f.db.update(
                            "UPDATE agent_organization SET enabled=0,revision=revision+1 WHERE"
                                    + " tenant_id='team'");
                    var org = s.organization.org.organization("team");
                    s.organization.org.update(
                            new OrganizationAccess.Organization(
                                    "team", org.revision(), org.name(), true, true, 0),
                            "admin");
                } else {
                    f.db.update(
                            "UPDATE agent_org_member SET enabled=0,revision=revision+1 WHERE"
                                    + " tenant_id='team' AND user_id=?",
                            account.userId());
                    var member = s.organization.org.member("team", account.userId());
                    s.organization.org.updateMember(
                            "team",
                            new OrganizationAccess.Member(
                                    member.userId(),
                                    member.revision(),
                                    member.displayName(),
                                    true,
                                    member.roleIds(),
                                    0),
                            "admin");
                }
                assertThrows(DurableStore.ProtocolException.class, () -> s.identity(old));
                assertEquals(
                        401,
                        assertThrows(UserLogins.Rejected.class, () -> s.logins.cookie(old.cookie()))
                                .status);
                if (wholeOrganization)
                    assertThrows(DurableStore.ProtocolException.class, () -> s.identity(bob));
                else assertNotNull(s.identity(bob));
                assertNotNull(s.identity(s.login("alice")));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void memberDisableAlsoFencesApplicationLoginsWhileOrganizationPolicyIsStaged(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var account = s.create("alice", false);
            var login = s.login("alice");
            var org = s.organization.org.organization("team");
            s.organization.org.update(
                    new OrganizationAccess.Organization(
                            "team", org.revision(), org.name(), false, true, 0),
                    "admin");
            var identity = s.identity(login);
            var c = f.store.create("staged_account", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(
                                                    1, "account login while policy staged"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            var member = s.organization.org.member("team", account.userId());
            s.organization.org.updateMember(
                    "team",
                    new OrganizationAccess.Member(
                            member.userId(),
                            member.revision(),
                            member.displayName(),
                            false,
                            member.roleIds(),
                            0),
                    "admin");
            assertFalse(f.store.owns(binding));
            assertEquals(
                    "CANCELLED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run.id()));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(login));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void reenablingMembersOrOrganizationsCannotResurrectTheirOldApplicationLogins(String backend) {
        for (boolean wholeOrganization : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend)) {
                var s = new Setup(f);
                var alice = s.create("alice", false);
                s.create("bob", false);
                var old = s.login("alice");
                var bob = s.login("bob");
                s.organization.organization("other", true);
                s.organization.role("other", "member", UserAccessPolicyTest.FULL, null);
                s.logins.create(
                        "other",
                        new UserLogins.Created("carol", "Carol", PASSWORD, false, Set.of("member")),
                        "admin");
                var carol = s.logins.password("other", "carol", PASSWORD, "other-address", null);
                var identity = s.identity(old);
                var c = f.store.create("lifecycle_revoke", identity);
                var binding =
                        f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
                var run =
                        f.store.claim(
                                f.store
                                        .accept(
                                                binding,
                                                DurableStoreTest.command(
                                                        1, "before organization deprovisioning"),
                                                identity)
                                        .runId(),
                                "worker",
                                30000);
                if (wholeOrganization) {
                    var org = s.organization.org.organization("team");
                    var disabled =
                            s.organization.org.update(
                                    new OrganizationAccess.Organization(
                                            "team",
                                            org.revision(),
                                            org.name(),
                                            org.managed(),
                                            false,
                                            0),
                                    "admin");
                    s.organization.org.update(
                            new OrganizationAccess.Organization(
                                    "team",
                                    disabled.revision(),
                                    org.name(),
                                    org.managed(),
                                    true,
                                    0),
                            "admin");
                } else {
                    var member = s.organization.org.member("team", alice.userId());
                    var disabled =
                            s.organization.org.updateMember(
                                    "team",
                                    new OrganizationAccess.Member(
                                            member.userId(),
                                            member.revision(),
                                            member.displayName(),
                                            false,
                                            member.roleIds(),
                                            0),
                                    "admin");
                    s.organization.org.updateMember(
                            "team",
                            new OrganizationAccess.Member(
                                    member.userId(),
                                    disabled.revision(),
                                    member.displayName(),
                                    true,
                                    member.roleIds(),
                                    0),
                            "admin");
                }
                assertFalse(f.store.owns(binding));
                assertEquals(
                        "CANCELLED",
                        f.db.queryForObject(
                                "SELECT status FROM agent_run WHERE run_id=?",
                                String.class,
                                run.id()));
                assertThrows(DurableStore.ProtocolException.class, () -> s.identity(old));
                assertEquals(
                        401,
                        assertThrows(
                                        UserLogins.Rejected.class,
                                        () -> s.logins.token(old.cookie(), s.csrf(old), null))
                                .status);
                if (wholeOrganization)
                    assertThrows(DurableStore.ProtocolException.class, () -> s.identity(bob));
                else assertNotNull(s.identity(bob));
                assertNotNull(s.identity(carol));
                assertNotNull(s.identity(s.login("alice")));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedOrganizationOrMemberDisableRollsBackLoginRevocation(String backend) {
        for (boolean wholeOrganization : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend)) {
                var s = new Setup(f);
                var account = s.create("alice", false);
                var login = s.login("alice");
                var member = s.organization.org.member("team", account.userId());
                var org = s.organization.org.organization("team");
                f.db.execute("DROP TABLE agent_admin_audit");
                assertThrows(
                        org.springframework.dao.DataAccessException.class,
                        () -> {
                            if (wholeOrganization)
                                s.organization.org.update(
                                        new OrganizationAccess.Organization(
                                                "team",
                                                org.revision(),
                                                org.name(),
                                                org.managed(),
                                                false,
                                                0),
                                        "admin");
                            else
                                s.organization.org.updateMember(
                                        "team",
                                        new OrganizationAccess.Member(
                                                member.userId(),
                                                member.revision(),
                                                member.displayName(),
                                                false,
                                                member.roleIds(),
                                                0),
                                        "admin");
                        });
                assertNotNull(s.identity(login));
                assertTrue(s.organization.org.organization("team").enabled());
                assertTrue(s.organization.org.member("team", account.userId()).enabled());
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void competingDifferentLoginRevocationsRecheckTheCallerAfterAcquiringTenantLock(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            s.create("alice", false);
            s.create("bob", false);
            var callers = List.of(s.login("alice"), s.login("alice"));
            var bob = s.login("bob");
            var bindings = new ArrayList<DurableStore.Binding>();
            var runs = new ArrayList<String>();
            for (var login : callers) {
                var identity = s.identity(login);
                var c = f.store.create("competing_logout_" + bindings.size(), identity);
                var binding =
                        f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
                bindings.add(binding);
                runs.add(
                        f.store
                                .claim(
                                        f.store
                                                .accept(
                                                        binding,
                                                        DurableStoreTest.command(
                                                                1, "work from competing login"),
                                                        identity)
                                                .runId(),
                                        "worker",
                                        30000)
                                .id());
            }
            var checked = new CyclicBarrier(2);
            var nodes =
                    List.of(org.mockito.Mockito.spy(s.logins), org.mockito.Mockito.spy(s.second));
            for (var node : nodes)
                org.mockito.Mockito.doAnswer(
                                call -> {
                                    var session = call.callRealMethod();
                                    checked.await(10, TimeUnit.SECONDS);
                                    return session;
                                })
                        .when(node)
                        .cookie(org.mockito.ArgumentMatchers.anyString());
            var attempts = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++) {
                var node = nodes.get(i);
                var login = callers.get(i);
                attempts.add(
                        pool.submit(
                                () -> {
                                    try {
                                        return node.revokeOtherSessions(
                                                login.cookie(),
                                                s.csrf(login),
                                                (String) login.body().get("accountKey"));
                                    } catch (UserLogins.Rejected ex) {
                                        assertEquals(401, ex.status);
                                        return -1;
                                    }
                                }));
            }
            var results = new ArrayList<Integer>();
            for (var result : attempts) results.add(result.get(15, TimeUnit.SECONDS));
            var sorted = new ArrayList<>(results);
            Collections.sort(sorted);
            assertEquals(List.of(-1, 1), sorted);
            for (int i = 0; i < 2; i++) {
                boolean won = results.get(i) == 1;
                assertEquals(won, f.store.owns(bindings.get(i)));
                assertEquals(
                        won ? "RUNNING" : "CANCELLED",
                        f.db.queryForObject(
                                "SELECT status FROM agent_run WHERE run_id=?",
                                String.class,
                                runs.get(i)));
                if (won) assertNotNull(s.identity(callers.get(i)));
                else {
                    var loser = callers.get(i);
                    assertThrows(DurableStore.ProtocolException.class, () -> s.identity(loser));
                }
            }
            assertNotNull(s.identity(bob));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='user_other_logins_revoked'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void revokeOtherLoginsIsAtomicIdempotentAndPreservesCurrentAndOtherUsers(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            s.create("alice", false);
            s.create("bob", false);
            var current = s.login("alice");
            var other = s.login("alice");
            var third = s.login("alice");
            var bob = s.login("bob");
            var bindings = new ArrayList<DurableStore.Binding>();
            var runs = new ArrayList<String>();
            for (var login : List.of(current, other, third, bob)) {
                var identity = s.identity(login);
                var c = f.store.create("bulk_login_" + bindings.size(), identity);
                var binding =
                        f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
                bindings.add(binding);
                runs.add(
                        f.store
                                .claim(
                                        f.store
                                                .accept(
                                                        binding,
                                                        DurableStoreTest.command(
                                                                1, "login-specific work"),
                                                        identity)
                                                .runId(),
                                        "worker",
                                        30000)
                                .id());
            }
            String key = (String) current.body().get("accountKey");
            assertEquals(
                    403,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.revokeOtherSessions(
                                                    current.cookie(), "bad", key))
                            .status);
            assertEquals(
                    409,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.revokeOtherSessions(
                                                    current.cookie(),
                                                    s.csrf(current),
                                                    (String) bob.body().get("accountKey")))
                            .status);
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<Integer>>();
            for (var node : List.of(s.logins, s.second))
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return node.revokeOtherSessions(
                                            current.cookie(), s.csrf(current), key);
                                }));
            gate.countDown();
            var counts = new ArrayList<Integer>();
            for (var result : attempts) counts.add(result.get(10, TimeUnit.SECONDS));
            Collections.sort(counts);
            assertEquals(List.of(0, 2), counts);
            for (int i = 0; i < 4; i++) {
                boolean retained = i == 0 || i == 3;
                assertEquals(retained, f.store.owns(bindings.get(i)));
                assertEquals(
                        retained ? "RUNNING" : "CANCELLED",
                        f.db.queryForObject(
                                "SELECT status FROM agent_run WHERE run_id=?",
                                String.class,
                                runs.get(i)));
            }
            assertNotNull(s.identity(current));
            assertNotNull(s.identity(bob));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(other));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(third));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='user_other_logins_revoked'",
                            Integer.class));
            assertEquals(1, s.logins.sessions(current.cookie(), key, "").items().size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void bulkLoginRevocationAuditFailureKeepsCredentialsAndExecutionOwnership(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.create("alice", false);
            var first = s.login("alice");
            var other = s.login("alice");
            var identity = s.identity(other);
            var c = f.store.create("bulk_rollback", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "must survive rollback"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () ->
                            s.logins.revokeOtherSessions(
                                    first.cookie(),
                                    s.csrf(first),
                                    (String) first.body().get("accountKey")));
            assertNotNull(s.identity(other));
            assertTrue(f.store.owns(binding));
            assertEquals(
                    "RUNNING",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tokenCapacityIsSharedPreservesLiveCredentialsAndReclaimsExpiredRowsInBoundedBatches(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f, 4);
            s.create("alice", false);
            var first = s.login("alice");
            var separate = s.login("alice");
            String key = (String) first.body().get("accountKey"),
                    id = s.logins.cookie(first.cookie()).id();
            s.logins.token(first.cookie(), s.csrf(first), key);
            s.second.token(first.cookie(), s.csrf(first), key);
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<UserLogins.Issued>>();
            for (var node : List.of(s.logins, s.second))
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return node.token(first.cookie(), s.csrf(first), key);
                                    } catch (UserLogins.Rejected ex) {
                                        assertEquals(429, ex.status);
                                        assertEquals("login_token_limit", ex.code);
                                        return null;
                                    }
                                }));
            gate.countDown();
            int winners = 0;
            for (var attempt : attempts) {
                var issued = attempt.get(10, TimeUnit.SECONDS);
                if (issued != null) {
                    winners++;
                    assertNotNull(s.identity(issued));
                }
            }
            assertEquals(1, winners);
            assertEquals(
                    4,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_token WHERE session_id=?",
                            Integer.class,
                            id));
            assertNotNull(s.identity(first));
            assertNotNull(s.identity(separate));
            assertNotNull(s.second.token(separate.cookie(), s.csrf(separate), key));
            assertEquals(
                    "login_token_limit",
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> s.logins.token(first.cookie(), s.csrf(first), key))
                            .code);
            f.db.update("UPDATE agent_login_token SET expires_at=1 WHERE session_id=?", id);
            for (int i = 0; i < 9; i++)
                f.db.update(
                        "INSERT INTO"
                            + " agent_login_token(token_hash,session_id,permissions_json,expires_at,created_at)"
                            + " VALUES(?,?,'[]',1,1)",
                        UUID.randomUUID().toString().replace("-", "")
                                + UUID.randomUUID().toString().replace("-", ""),
                        id);
            var recovered = s.second.token(first.cookie(), s.csrf(first), key);
            assertNotNull(s.identity(recovered));
            assertEquals(
                    10,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_token WHERE session_id=?",
                            Integer.class,
                            id));
            for (int i = 0; i < 3; i++) s.logins.token(first.cookie(), s.csrf(first), key);
            assertEquals(
                    4,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_token WHERE session_id=?",
                            Integer.class,
                            id));
            assertNotNull(s.identity(recovered));
            assertEquals(
                    "login_token_limit",
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> s.second.token(first.cookie(), s.csrf(first), key))
                            .code);
        }
    }

    @org.junit.jupiter.api.Test
    void tokenCapacityConfigurationIsBoundedAndBackwardCompatible() {
        assertEquals(64, new UserLoginSettings().maxActiveTokens());
        for (int invalid : new int[] {0, 1, 1025})
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new UserLoginSettings(
                                    false, false, "", 30000, 60000, 4, 12, 120, invalid));
        assertEquals(
                2,
                new UserLoginSettings(false, false, "", 30000, 60000, 4, 12, 120, 2)
                        .maxActiveTokens());
        assertEquals(
                1024,
                new UserLoginSettings(false, false, "", 30000, 60000, 4, 12, 120, 1024)
                        .maxActiveTokens());
    }

    static UserLogins.Issued legacyLogin(DurableStoreTest.Fixture f, Setup setup, String user) {
        // Seed the V24 layout rather than invoking a newer session writer against an old schema.
        String cookie = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),
                csrf = UUID.randomUUID().toString();
        cookie =
                cookie.substring(0, 20)
                        + UUID.randomUUID().toString().replace("-", "").substring(0, 23);
        try {
            String digest =
                    HexFormat.of()
                            .formatHex(
                                    java.security.MessageDigest.getInstance("SHA-256")
                                            .digest(
                                                    cookie.getBytes(
                                                            java.nio.charset.StandardCharsets
                                                                    .UTF_8)));
            f.db.update(
                    "INSERT INTO"
                        + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source)"
                        + " SELECT ?,?,?,tenant_id,user_id,password_revision,0,?,?,'password' FROM"
                        + " agent_user_account WHERE tenant_id='team' AND user_id=?",
                    UUID.randomUUID().toString(),
                    digest,
                    csrf,
                    f.store.now() + 60000,
                    f.store.now(),
                    user);
            return new UserLogins.Issued(setup.logins.token(cookie, csrf, null).body(), cookie);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void upgradingSessionPaginationPreservesLoginsAndSupportsDeepIndexedPages(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    org.flywaydb.core.Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("24")
                            .load();
            old.clean();
            old.migrate();
            var s = new Setup(f);
            var account = s.create("alice", false);
            var login = legacyLogin(f, s, account.userId());
            String id = s.logins.cookie(login.cookie()).id(),
                    key = (String) login.body().get("accountKey");
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < 10005; i++)
                rows.add(
                        new Object[] {
                            String.format(Locale.ROOT, "00000000-0000-0000-0000-%012d", i * 1000),
                            String.format(Locale.ROOT, "%064d", i),
                            id
                        });
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source)"
                        + " SELECT"
                        + " ?,?,csrf_token,tenant_id,user_id,password_revision,0,expires_at+3600000,created_at,auth_source"
                        + " FROM agent_login_session WHERE session_id=?",
                    rows);
            var bobAccount = s.create("bob", false);
            var bob = legacyLogin(f, s, bobAccount.userId());
            String bobId = s.logins.cookie(bob.cookie()).id();
            var neighbors = new ArrayList<Object[]>();
            for (int i = 1; neighbors.size() < 3000; i++)
                if (i % 1000 != 0)
                    neighbors.add(
                            new Object[] {
                                String.format(
                                        Locale.ROOT, "00000000-0000-0000-0000-%012d", 9950000 + i),
                                String.format(Locale.ROOT, "%064d", 1000000 + i),
                                bobId
                            });
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source)"
                        + " SELECT"
                        + " ?,?,csrf_token,tenant_id,user_id,password_revision,0,expires_at+3600000,created_at,auth_source"
                        + " FROM agent_login_session WHERE session_id=?",
                    neighbors);
            var upgrade =
                    org.flywaydb.core.Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .target("25")
                            .load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertNotNull(s.identity(login));
            String cursor = "";
            var seen = new HashSet<String>();
            int pages = 0;
            do {
                var page = s.logins.sessions(login.cookie(), key, cursor);
                page.items().forEach(item -> assertTrue(seen.add(item.id())));
                cursor = page.nextCursor();
                assertTrue(++pages <= 201);
            } while (!cursor.isEmpty());
            assertEquals(10006, seen.size());
            assertEquals(201, pages);
            if (!backend.equals("h2")) {
                f.db.execute("ANALYZE TABLE agent_login_session");
                var plan =
                        f.db.queryForList(
                                        "EXPLAIN SELECT"
                                            + " session_id,auth_source,created_at,expires_at FROM"
                                            + " agent_login_session WHERE tenant_id=? AND user_id=?"
                                            + " AND revoked=0 AND expires_at>? AND session_id>?"
                                            + " ORDER BY session_id LIMIT 51",
                                        "team",
                                        account.userId(),
                                        f.store.now(),
                                        "00000000-0000-0000-0000-000009950000")
                                .getFirst();
                assertEquals("account_login_order", plan.get("key"));
                assertFalse(String.valueOf(plan.get("Extra")).contains("filesort"));
                System.out.println("Login cursor MySQL plan: " + plan);
            }
            assertTrue(s.logins.cookie(login.cookie()).hasPassword());
            f.db.update(
                    "UPDATE agent_user_account SET password_hash=NULL WHERE tenant_id='team' AND"
                            + " user_id=?",
                    account.userId());
            assertFalse(s.logins.cookie(login.cookie()).hasPassword());
            assertFalse(s.logins.account("team", account.userId()).hasPassword());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void ownSessionRevocationFencesOnlyTheSelectedLoginAndIsIdempotent(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.create("alice", false);
            s.create("bob", false);
            var first = s.login("alice");
            var other = s.login("alice");
            var bob = s.login("bob");
            String key = (String) first.body().get("accountKey"),
                    id = s.logins.cookie(other.cookie()).id();
            var identity = s.identity(other);
            var c = f.store.create("device_revoke", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "active device task"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            assertEquals(2, s.second.sessions(first.cookie(), key, "").items().size());
            assertEquals(
                    403,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> s.logins.revokeSession(first.cookie(), "wrong", key, id))
                            .status);
            assertEquals(
                    409,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.revokeSession(
                                                    first.cookie(),
                                                    s.csrf(first),
                                                    (String) bob.body().get("accountKey"),
                                                    id))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.revokeSession(
                                                    first.cookie(),
                                                    s.csrf(first),
                                                    key,
                                                    s.logins.cookie(bob.cookie()).id()))
                            .status);
            assertEquals(
                    409,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.revokeSession(
                                                    first.cookie(),
                                                    s.csrf(first),
                                                    key,
                                                    s.logins.cookie(first.cookie()).id()))
                            .status);
            s.second.revokeSession(first.cookie(), s.csrf(first), key, id);
            s.logins.revokeSession(first.cookie(), s.csrf(first), key, id);
            assertFalse(f.store.owns(binding));
            assertEquals(
                    "CANCELLED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run.id()));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(other));
            assertNotNull(s.identity(first));
            assertNotNull(s.identity(bob));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='user_login_revoked'",
                            Integer.class));
            assertEquals(1, s.logins.sessions(first.cookie(), key, "").items().size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sessionListHasBoundedPagesAndAuditFailureRollsBackRevocation(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.create("alice", false);
            var first = s.login("alice");
            var other = s.login("alice");
            String key = (String) first.body().get("accountKey"),
                    id = s.logins.cookie(other.cookie()).id();
            for (int i = 0; i < 51; i++)
                f.db.update(
                        "INSERT INTO"
                            + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source)"
                            + " SELECT"
                            + " ?,?,csrf_token,tenant_id,user_id,password_revision,0,expires_at,created_at,auth_source"
                            + " FROM agent_login_session WHERE session_id=?",
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString().replace("-", "")
                                + UUID.randomUUID().toString().replace("-", ""),
                        id);
            var page = s.logins.sessions(first.cookie(), key, "");
            assertEquals(50, page.items().size());
            assertFalse(page.nextCursor().isEmpty());
            var last = s.second.sessions(first.cookie(), key, page.nextCursor());
            assertEquals(3, last.items().size());
            assertEquals("", last.nextCursor());
            var ids = new HashSet<String>();
            page.items().forEach(item -> assertTrue(ids.add(item.id())));
            last.items().forEach(item -> assertTrue(ids.add(item.id())));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.logins.sessions(first.cookie(), key, "bad"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.logins.sessions(first.cookie(), "", ""));
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () -> s.logins.revokeSession(first.cookie(), s.csrf(first), key, id));
            assertNotNull(s.identity(other));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentDisableAndPasswordResetCannotOverwriteEachOtherOrRevokeAnotherAccount(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            var account = s.create("alice", false);
            s.create("bob", false);
            var alice = s.login("alice");
            var bob = s.login("bob");
            var identity = s.identity(alice);
            long passwordRevision =
                    f.db.queryForObject(
                            "SELECT password_revision FROM agent_user_account WHERE"
                                    + " tenant_id='team' AND user_id=?",
                            Long.class,
                            account.userId());
            var credentials = f.store.create("concurrent_credentials", identity);
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(
                                                    1, "active before account change"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<String>>();
            attempts.add(
                    pool.submit(
                            () -> {
                                gate.await();
                                try {
                                    s.logins.update(
                                            "team",
                                            account.userId(),
                                            account.revision(),
                                            "Disabled Alice",
                                            false,
                                            "admin");
                                    return "disabled";
                                } catch (UserLogins.Conflict ex) {
                                    return null;
                                }
                            }));
            attempts.add(
                    pool.submit(
                            () -> {
                                gate.await();
                                try {
                                    s.second.resetPassword(
                                            "team",
                                            account.userId(),
                                            new UserLogins.Password(
                                                    CHANGED, true, account.revision()),
                                            "admin");
                                    return "reset";
                                } catch (UserLogins.Conflict ex) {
                                    return null;
                                }
                            }));
            gate.countDown();
            var winners = new ArrayList<String>();
            for (var attempt : attempts) {
                var value = attempt.get(15, TimeUnit.SECONDS);
                if (value != null) winners.add(value);
            }
            assertEquals(1, winners.size());
            var saved = s.logins.account("team", account.userId());
            assertEquals(account.revision() + 1, saved.revision());
            assertEquals(winners.getFirst().equals("reset"), saved.enabled());
            assertEquals(
                    passwordRevision + (winners.getFirst().equals("reset") ? 1 : 0),
                    f.db.queryForObject(
                            "SELECT password_revision FROM agent_user_account WHERE"
                                    + " tenant_id='team' AND user_id=?",
                            Long.class,
                            account.userId()));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(alice));
            assertNotNull(s.identity(bob));
            assertFalse(f.store.owns(binding));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertEquals(
                    binding.epoch() + 1,
                    f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            credentials.session_id()));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='team' AND"
                                    + " user_id=? AND action_name IN"
                                    + " ('account_updated','account_password_reset')",
                            Integer.class,
                            account.userId()));
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final String PASSWORD = "temporary account password 123",
            CHANGED = "replacement account password 456";

    @org.junit.jupiter.api.Test
    void passwordLoginResolvesTenantAndRejectsAmbiguousNamesWithoutOpeningSessions() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var s = new Setup(f);
            var account = s.create("unique", false);
            var issued = s.logins.password(null, "UNIQUE", PASSWORD, "discovery-address", null);
            assertEquals(account.userId(), s.identity(issued).user());
            assertEquals("team", s.identity(issued).tenant());
            assertEquals(
                    401,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.password(
                                                    null,
                                                    "missing",
                                                    PASSWORD,
                                                    "missing-address",
                                                    null))
                            .status);
            s.organization.organization("other", true);
            s.organization.role("other", "member", UserAccessPolicyTest.FULL, null);
            s.logins.create(
                    "other",
                    new UserLogins.Created("unique", "Other", PASSWORD, false, Set.of("member")),
                    "admin");
            int count =
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Integer.class);
            assertEquals(
                    401,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.password(
                                                    "",
                                                    "unique",
                                                    PASSWORD,
                                                    "ambiguous-address",
                                                    null))
                            .status);
            assertEquals(
                    count,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Integer.class));
            assertNotNull(s.logins.password("team", "unique", PASSWORD, "legacy-address", null));
        }
    }

    @org.junit.jupiter.api.Test
    void acceptedNativeRunOutlivesAccessTokenButNotItsLoginSession() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var s = new Setup(f);
            s.create("task-owner", false);
            var issued = s.login("task-owner");
            var caller = s.identity(issued);
            var security = s.organization.base.security;
            var shortCaller =
                    new SessionSecurity.Identity(
                            caller.tenant(),
                            caller.user(),
                            caller.permissions(),
                            caller.profile(),
                            System.currentTimeMillis() + 10000,
                            caller.loginSession());
            var session =
                    f.store.create(java.util.UUID.randomUUID().toString(), shortCaller, "default");
            var channels =
                    new org.streamagent.domain.security.ConversationChannels(
                            f.db,
                            f.store,
                            security,
                            org.mockito.Mockito.mock(
                                    org.streamagent.infrastructure.output.AudioStorage.class),
                            16,
                            32);
            var opened =
                    channels.open(
                            "Bearer " + s.token(issued),
                            session.session_id(),
                            "web",
                            "device",
                            List.of());
            var accepted =
                    channels.submit(
                            "Bearer " + s.token(issued),
                            session.session_id(),
                            "web",
                            "device",
                            ((Number) opened.get("connection_epoch")).longValue(),
                            new DurableStore.Command(
                                    "accepted-native",
                                    1,
                                    "text.submit",
                                    "accepted work",
                                    "",
                                    null));
            var run = f.store.claim(accepted.runId(), "worker", 10000);
            assertNotNull(run);
            var frozen =
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(
                                    f.db.queryForObject(
                                            "SELECT caller_identity_json FROM agent_run WHERE"
                                                    + " run_id=?",
                                            String.class,
                                            run.id()),
                                    SessionSecurity.Identity.class);
            assertTrue(frozen.expiresAt() > caller.expiresAt());
            assertEquals(caller.permissions(), frozen.permissions());
            assertEquals(caller.loginSession(), frozen.loginSession());
            var expired =
                    new SessionSecurity.Identity(
                            shortCaller.tenant(),
                            shortCaller.user(),
                            shortCaller.permissions(),
                            shortCaller.profile(),
                            1,
                            shortCaller.loginSession());
            f.db.update(
                    "UPDATE agent_session SET identity_expires_at=1,identity_json=? WHERE"
                            + " session_id=?",
                    new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(expired),
                    session.session_id());
            assertTrue(f.store.active(run));
            assertTrue(f.store.beginExecution(run));
            assertTrue(f.store.renew(run, 10000));
            try (var scope = security.openRunPermissions(run)) {
                assertTrue(f.store.active(run));
            }
            f.db.update(
                    "UPDATE agent_login_session SET expires_at=1 WHERE session_id=?",
                    caller.loginSession());
            assertFalse(f.store.active(run));
            assertFalse(f.store.renew(run, 10000));
        }
    }

    static final class Setup {
        final OrganizationAccessTest.Setup organization;
        final UserLogins logins, second;
        final UserLoginSettings settings;

        Setup(DurableStoreTest.Fixture f) {
            this(f, 64);
        }

        Setup(DurableStoreTest.Fixture f, int maxActiveTokens) {
            this(f, maxActiveTokens, 32);
        }

        Setup(DurableStoreTest.Fixture f, int maxActiveTokens, int maxActiveSessions) {
            settings =
                    new UserLoginSettings(
                            true,
                            false,
                            "",
                            30000,
                            60000,
                            4,
                            12,
                            120,
                            maxActiveTokens,
                            maxActiveSessions);
            organization = new OrganizationAccessTest.Setup(f);
            organization.organization("team", true);
            organization.role("team", "member", UserAccessPolicyTest.FULL, null);
            var base = organization.base;
            var hasher = new CredentialHasher(settings);
            logins =
                    new UserLogins(
                            f.db,
                            f.store,
                            base.governance,
                            organization.org,
                            base.policy,
                            base.audit,
                            hasher,
                            settings,
                            base.json);
            second =
                    new UserLogins(
                            f.db,
                            f.store,
                            base.governance,
                            organization.org,
                            base.policy,
                            base.audit,
                            hasher,
                            settings,
                            base.json);
            var beans = new StaticListableBeanFactory();
            beans.addBean("logins", logins);
            ReflectionTestUtils.setField(
                    base.security, "logins", beans.getBeanProvider(UserLogins.class));
        }

        UserLogins.Account create(String name, boolean change) {
            return logins.create(
                    "team",
                    new UserLogins.Created(name, name, PASSWORD, change, Set.of("member")),
                    "test-admin");
        }

        UserLogins.Issued login(String name) {
            return logins.password("team", name, PASSWORD, "test-address", null);
        }

        String token(UserLogins.Issued issued) {
            return (String) issued.body().get("accessToken");
        }

        String csrf(UserLogins.Issued issued) {
            return (String) issued.body().get("csrfToken");
        }

        SessionSecurity.Identity identity(UserLogins.Issued issued) {
            return organization.base.security.currentIdentity("Bearer " + token(issued));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void
            passwordLoginIsSharedAcrossNodesKeepsSecretsHashedAndCarriesRevocableProvenanceThroughPolicies(
                    String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var account = s.create("Alice", false);
            assertEquals("alice", account.loginName());
            assertTrue(account.userId().startsWith("account:"));
            var issued = s.second.password("team", "ALICE", PASSWORD, "another-node", null);
            var identity = s.identity(issued);
            assertEquals(account.userId(), identity.user());
            assertNotNull(identity.loginSession());
            assertEquals(UserAccessPolicyTest.FULL, identity.permissions());
            var c = f.store.create("local_identity", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "authenticated local task"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            assertEquals(
                    identity.loginSession(),
                    f.db.queryForObject(
                            "SELECT login_session_id FROM agent_session WHERE session_id=?",
                            String.class,
                            c.session_id()));
            assertEquals(
                    identity.loginSession(),
                    s.organization.base.security.identity(c.session_id()).loginSession());
            String stored =
                    f.db.queryForObject(
                            "SELECT password_hash FROM agent_user_account WHERE user_id=?",
                            String.class,
                            account.userId());
            assertTrue(stored.startsWith("{pbkdf2-sha256-v1}"));
            assertFalse(stored.contains(PASSWORD));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_login_session")
                            .toString()
                            .contains(issued.cookie()));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_login_token")
                            .toString()
                            .contains(s.token(issued)));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_admin_audit")
                            .toString()
                            .contains(PASSWORD));
            String forged =
                    SessionSecurityTest.token(
                            "team",
                            account.userId(),
                            String.join(" ", UserAccessPolicyTest.FULL),
                            "test-issuer",
                            "test-app",
                            System.currentTimeMillis() + 120000);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.organization.base.security.verify(forged));
            assertTrue(
                    s.second.logout(issued.cookie(), "Bearer " + s.token(issued), s.csrf(issued)));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(issued));
            assertFalse(f.store.owns(binding));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void refreshingChatWithAnotherLoginDoesNotEraseTheActiveRunsOriginalLoginProvenance(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.create("alice", false);
            var first = s.login("alice");
            var next = s.login("alice");
            var identity = s.identity(first);
            var c = f.store.create("login_provenance", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            String run =
                    f.store
                            .accept(
                                    binding,
                                    DurableStoreTest.command(1, "preserve submitting login"),
                                    identity)
                            .runId();
            assertEquals(
                    identity.loginSession(),
                    f.db.queryForObject(
                            "SELECT login_session_id FROM agent_run WHERE run_id=?",
                            String.class,
                            run));
            f.store.refreshIdentity(
                    c.session_id(), c.resume_token(), c.client_stream_id(), s.identity(next));
            assertEquals(
                    s.identity(next).loginSession(),
                    s.organization.base.security.identity(c.session_id()).loginSession());
            var other = f.store.create("another_login_task", s.identity(next));
            var otherBinding =
                    f.store.attach(
                            other.session_id(), other.resume_token(), other.client_stream_id(), 0);
            String otherRun =
                    f.store
                            .accept(
                                    otherBinding,
                                    DurableStoreTest.command(1, "belongs to other login"),
                                    s.identity(next))
                            .runId();
            s.logins.logout(first.cookie(), "Bearer " + s.token(first), s.csrf(first));
            assertEquals("CANCELLED", f.store.run(run).status());
            assertEquals("CREATED", f.store.run(otherRun).status());
            assertTrue(f.store.owns(otherBinding));
            assertNotNull(s.identity(next));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tokenRefreshRateLimitIsSharedAndIndependentOfOtherLoginSessions(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.create("alice", false);
            var first = s.login("alice");
            var second = s.login("alice");
            for (int i = 0; i < 60; i++)
                assertNotNull(
                        s.second
                                .token(first.cookie(), s.csrf(first), null)
                                .body()
                                .get("accessToken"));
            assertEquals(
                    429,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> s.logins.token(first.cookie(), s.csrf(first), null))
                            .status);
            assertNotNull(
                    s.logins
                            .token(second.cookie(), s.csrf(second), null)
                            .body()
                            .get("accessToken"));
            assertEquals(
                    403,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> s.logins.token(second.cookie(), "wrong", null))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void mandatoryPasswordChangeIssuesNoBusinessTokenAndRotatesEveryOldCredential(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var account = s.create("alice", true);
            var initial = s.login("alice");
            assertEquals(true, initial.body().get("passwordChangeRequired"));
            assertFalse(initial.body().containsKey("accessToken"));
            assertEquals(
                    409,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> s.logins.token(initial.cookie(), s.csrf(initial), null))
                            .status);
            assertEquals(
                    401,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.changePassword(
                                                    initial.cookie(),
                                                    s.csrf(initial),
                                                    "wrong",
                                                    CHANGED,
                                                    "test-address",
                                                    null))
                            .status);
            var changed =
                    s.logins.changePassword(
                            initial.cookie(),
                            s.csrf(initial),
                            PASSWORD,
                            CHANGED,
                            "test-address",
                            (String) initial.body().get("accountKey"));
            assertFalse(s.logins.account("team", account.userId()).passwordChangeRequired());
            assertNotNull(s.identity(changed));
            assertThrows(UserLogins.Rejected.class, () -> s.logins.cookie(initial.cookie()));
            assertThrows(UserLogins.Rejected.class, () -> s.login("alice"));
            assertNotNull(
                    s.second
                            .password("team", "alice", CHANGED, "test-address", null)
                            .body()
                            .get("accessToken"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void resetDisableAndExpectedAccountChecksDoNotRevokeAnotherUsersCookie(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var a = s.create("alice", false);
            var b = s.create("bob", false);
            var ia = s.login("alice");
            var ib = s.login("bob");
            assertEquals(
                    409,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.token(
                                                    ib.cookie(),
                                                    s.csrf(ib),
                                                    (String) ia.body().get("accountKey")))
                            .status);
            assertFalse(s.logins.logout(ib.cookie(), "Bearer " + s.token(ia), s.csrf(ia)));
            assertNotNull(s.identity(ib));
            var next = s.login("alice");
            s.second.resetPassword(
                    "team",
                    a.userId(),
                    new UserLogins.Password(CHANGED, true, a.revision()),
                    "admin");
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(next));
            assertNotNull(s.identity(ib));
            var changed = s.logins.password("team", "alice", CHANGED, "test-address", null);
            assertEquals(true, changed.body().get("passwordChangeRequired"));
            s.second.update("team", b.userId(), b.revision(), "Bob disabled", false, "admin");
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(ib));
            var disabled = s.logins.account("team", b.userId());
            s.logins.update("team", b.userId(), disabled.revision(), "Bob enabled", true, "admin");
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(ib));
            assertNotNull(s.login("bob").body().get("accessToken"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedLoginRateLimitSurvivesNodeChangesAndUnknownAccountsHaveTheSameError(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.create("alice", false);
            for (int i = 0; i < 12; i++)
                assertEquals(
                        401,
                        assertThrows(
                                        UserLogins.Rejected.class,
                                        () ->
                                                s.second.password(
                                                        "team",
                                                        "alice",
                                                        "wrong",
                                                        "test-address",
                                                        null))
                                .status);
            assertEquals(
                    429,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.password(
                                                    "team",
                                                    "alice",
                                                    PASSWORD,
                                                    "different-address",
                                                    null))
                            .status);
            assertEquals(
                    "invalid_login",
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.logins.password(
                                                    "team",
                                                    "unknown",
                                                    "wrong",
                                                    "test-address",
                                                    null))
                            .code);
            f.db.update("UPDATE agent_login_throttle SET window_start=1");
            assertNotNull(s.login("alice").body().get("accessToken"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void
            auditFailureRollsBackCredentialResetAndCleanupRemovesExpiredAuthenticationWithoutDeletingChat(
                    String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var account = s.create("alice", false);
            var issued = s.login("alice");
            var identity = s.identity(issued);
            var c = f.store.create("keep_history", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            String hash =
                    f.db.queryForObject(
                            "SELECT password_hash FROM agent_user_account WHERE user_id=?",
                            String.class,
                            account.userId());
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () ->
                            s.second.resetPassword(
                                    "team",
                                    account.userId(),
                                    new UserLogins.Password(CHANGED, true, account.revision()),
                                    "admin"));
            assertEquals(
                    hash,
                    f.db.queryForObject(
                            "SELECT password_hash FROM agent_user_account WHERE user_id=?",
                            String.class,
                            account.userId()));
            assertTrue(f.store.owns(binding));
            assertNotNull(s.identity(issued));
            f.db.update("UPDATE agent_login_token SET expires_at=1");
            f.db.update("UPDATE agent_login_session SET expires_at=1");
            s.logins.cleanup();
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Integer.class));
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(issued));
        }
    }
}
