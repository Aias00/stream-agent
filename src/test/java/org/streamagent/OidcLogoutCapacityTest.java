package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.UserLogins;

import java.util.*;
import java.util.stream.Stream;

/** Synthetic persisted populations test maintenance limits, not an SSO sign-in throughput claim. */
class OidcLogoutCapacityTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static String number(int i) {
        return String.format(Locale.ROOT, "%064x", i);
    }

    static String token(OidcLoginTest.Setup s, OidcLoginTest.Provider p) throws Exception {
        return OidcBackchannelTest.sign(
                p, OidcBackchannelTest.claims(p, "subject-alice", null), false);
    }

    static void busy(OidcLogin node, String token) {
        var failure = assertThrows(UserLogins.Rejected.class, () -> node.backchannelLogout(token));
        assertEquals(503, failure.status);
        assertEquals("oidc_logout_busy", failure.code);
    }

    static long revoked(DurableStoreTest.Fixture f) {
        return f.db.queryForObject(
                "SELECT COUNT(*) FROM agent_login_session WHERE auth_source='oidc' AND revoked=1",
                Long.class);
    }

    static List<String> cloneSessions(DurableStoreTest.Fixture f, String source, int count) {
        var rows = new ArrayList<Object[]>();
        var ids = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            String id = UUID.randomUUID().toString();
            ids.add(id);
            rows.add(new Object[] {id, number(i), source});
        }
        f.db.batchUpdate(
                "INSERT INTO"
                    + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source,provider_key,subject_hash,sid_hash)"
                    + " SELECT"
                    + " ?,?,csrf_token,tenant_id,user_id,password_revision,0,expires_at,created_at,auth_source,provider_key,subject_hash,sid_hash"
                    + " FROM agent_login_session WHERE session_id=?",
                rows);
        return ids;
    }

    @ParameterizedTest
    @MethodSource("databases")
    void fullEventStoreRejectsAtomicallyAndExpiryCleanupRemovesOnlyOneBoundedBatch(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            OidcBackchannelTest.enable(s);
            s.bind("alice", "subject-alice");
            OidcBackchannelTest.login(s, p, "a");
            long at = f.store.now();
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < 10000; i++)
                rows.add(
                        new Object[] {
                            s.settings.providerKey(), number(i), "f".repeat(64), at, at + 900000
                        });
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_oidc_logout_event(provider_key,jti_hash,subject_hash,issued_at,expires_at)"
                        + " VALUES(?,?,?,?,?)",
                    rows);
            String token = token(s, p);
            busy(s.first, token);
            assertEquals(0, revoked(f));
            assertEquals(
                    10000,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            f.db.update("UPDATE agent_oidc_logout_event SET expires_at=0");
            assertTrue(s.second.backchannelLogout(token));
            assertEquals(1, revoked(f));
            assertEquals(
                    9001,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            assertEquals(
                    9000,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event WHERE expires_at=0",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void maximumLoginBatchIsAtomicAndDoesNotRescanBusinessSessionsForEveryLogin(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            OidcBackchannelTest.enable(s);
            s.bind("alice", "subject-alice");
            var active = OidcBackchannelTest.login(s, p, "a");
            var ids = cloneSessions(f, s.identity(active).loginSession(), 4096);
            String token = token(s, p);
            busy(s.first, token);
            assertEquals(0, revoked(f));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
            f.db.update("DELETE FROM agent_login_session WHERE session_id=?", ids.getLast());
            var database = org.mockito.Mockito.spy(f.db);
            ReflectionTestUtils.setField(s.logins, "db", database);
            assertTrue(s.second.backchannelLogout(token));
            assertEquals(4096, revoked(f));
            assertEquals(
                    4096,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
            long reads =
                    org.mockito.Mockito.mockingDetails(database).getInvocations().stream()
                            .filter(
                                    call ->
                                            call.getMethod().getName().equals("queryForList")
                                                    && call.getArguments()[0] instanceof String sql
                                                    && (sql.startsWith(
                                                                    "SELECT s.session_id FROM"
                                                                            + " agent_session s")
                                                            || sql.startsWith(
                                                                    "SELECT DISTINCT r.session_id"
                                                                            + " FROM agent_run r")))
                            .count();
            System.out.println(
                    "Logout capacity fencing reads: "
                            + (backend.equals("h2") ? "h2" : "mysql")
                            + " = "
                            + reads);
            assertTrue(
                    reads <= 64,
                    "4096 logins must not trigger per-login business-session scans: " + reads);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void auditFailureAfterMultipleBatchesRollsBackEveryLoginAndRun(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            OidcBackchannelTest.enable(s);
            s.bind("alice", "subject-alice");
            var active = OidcBackchannelTest.login(s, p, "a");
            var identity = s.identity(active);
            cloneSessions(f, identity.loginSession(), 300);
            var credentials = f.store.create("bulk-rollback", identity);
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
                                                    1, "active during bulk logout"),
                                            identity)
                                    .runId(),
                            "worker",
                            300000);
            var original =
                    (org.streamagent.domain.admin.AdminAudit)
                            ReflectionTestUtils.getField(s.logins, "audit");
            var audit = org.mockito.Mockito.spy(original);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            org.mockito.Mockito.doAnswer(
                            call -> {
                                if (calls.incrementAndGet() == 251)
                                    throw new IllegalStateException("fixture late audit failure");
                                return call.callRealMethod();
                            })
                    .when(audit)
                    .record(
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.eq("oidc_backchannel_logout"),
                            org.mockito.ArgumentMatchers.anyMap());
            ReflectionTestUtils.setField(s.logins, "audit", audit);
            String token = token(s, p);
            assertEquals(
                    503,
                    assertThrows(UserLogins.Rejected.class, () -> s.first.backchannelLogout(token))
                            .status);
            assertEquals(0, revoked(f));
            assertTrue(f.store.owns(binding));
            assertTrue(f.store.active(run));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
            assertTrue(s.second.backchannelLogout(token));
            assertEquals(301, revoked(f));
            assertFalse(f.store.owns(binding));
            assertFalse(f.store.active(run));
            assertEquals(
                    301,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void batchingFencesActiveWorkWithoutTouchingDetachedCompletedHistory(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            OidcBackchannelTest.enable(s);
            s.bind("alice", "subject-alice");
            var identity = s.identity(OidcBackchannelTest.login(s, p, "a"));
            var history = f.store.create("detached-history", identity);
            var old =
                    f.store.attach(
                            history.session_id(),
                            history.resume_token(),
                            history.client_stream_id(),
                            0);
            var done =
                    f.store.claim(
                            f.store
                                    .accept(old, DurableStoreTest.command(1, "history"), identity)
                                    .runId(),
                            "worker",
                            300000);
            f.store.complete(done, "preserved history");
            f.store.detach(old);
            long before =
                    f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            old.sessionId());
            var current = f.store.create("active-session", identity);
            var live =
                    f.store.attach(
                            current.session_id(),
                            current.resume_token(),
                            current.client_stream_id(),
                            0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(live, DurableStoreTest.command(1, "active"), identity)
                                    .runId(),
                            "worker",
                            300000);
            assertTrue(s.first.backchannelLogout(token(s, p)));
            assertFalse(f.store.owns(live));
            assertFalse(f.store.active(run));
            assertEquals(
                    before,
                    f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            old.sessionId()));
            assertEquals("COMPLETED", f.store.run(done.id()).status());
        }
    }

    static void copy(
            DurableStoreTest.Fixture f, String table, String condition, String tenant, int index) {
        var row = f.db.queryForMap("SELECT * FROM " + table + " WHERE " + condition);
        row.put("tenant_id", tenant);
        if (table.equals("agent_login_session")) {
            row.put("session_id", UUID.randomUUID().toString());
            row.put("cookie_hash", number(index));
        }
        String columns = String.join(",", row.keySet()),
                slots = String.join(",", Collections.nCopies(row.size(), "?"));
        f.db.update(
                "INSERT INTO " + table + "(" + columns + ") VALUES(" + slots + ")",
                row.values().toArray());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tenantLimitRejectsAllWorkButTheExactBoundaryCanRevokeAcrossTenants(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            OidcBackchannelTest.enable(s);
            var account = s.bind("alice", "subject-alice");
            OidcBackchannelTest.login(s, p, "a");
            String user = account.userId();
            // Rows originate from controlled fixture identifiers, never request input.
            for (int i = 0; i < 512; i++) {
                String tenant = "capacity-" + i;
                copy(f, "agent_organization", "tenant_id='team'", tenant, i);
                copy(f, "agent_tenant_policy", "tenant_id='team'", tenant, i);
                copy(f, "agent_org_role", "tenant_id='team' AND role_id='member'", tenant, i);
                copy(
                        f,
                        "agent_org_member",
                        "tenant_id='team' AND user_id='" + user + "'",
                        tenant,
                        i);
                copy(
                        f,
                        "agent_org_member_role",
                        "tenant_id='team' AND user_id='" + user + "' AND role_id='member'",
                        tenant,
                        i);
                copy(
                        f,
                        "agent_user_account",
                        "tenant_id='team' AND user_id='" + user + "'",
                        tenant,
                        i);
                copy(
                        f,
                        "agent_oidc_binding",
                        "tenant_id='team' AND user_id='" + user + "'",
                        tenant,
                        i);
                copy(f, "agent_login_session", "tenant_id='team'", tenant, i);
            }
            String token = token(s, p);
            busy(s.first, token);
            assertEquals(0, revoked(f));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            f.db.update("DELETE FROM agent_login_session WHERE tenant_id='capacity-511'");
            assertTrue(s.second.backchannelLogout(token));
            assertEquals(512, revoked(f));
            assertEquals(
                    512,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
        }
    }
}
