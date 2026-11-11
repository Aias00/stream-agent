package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.UserLogins;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class OidcBackchannelTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static void enable(OidcLoginTest.Setup setup) {
        for (var node : List.of(setup.first, setup.second))
            ReflectionTestUtils.setField(node, "backchannelEnabled", true);
    }

    static JWTClaimsSet.Builder claims(OidcLoginTest.Provider p, String subject, String sid) {
        var b =
                new JWTClaimsSet.Builder()
                        .issuer(p.origin)
                        .audience("client")
                        .issueTime(new Date(System.currentTimeMillis() - 1000))
                        .expirationTime(new Date(System.currentTimeMillis() + 120000))
                        .jwtID(UUID.randomUUID().toString())
                        .claim(
                                "events",
                                Map.of(
                                        "http://schemas.openid.net/event/backchannel-logout",
                                        Map.of()));
        if (subject != null) b.subject(subject);
        if (sid != null) b.claim("sid", sid);
        return b;
    }

    static String sign(OidcLoginTest.Provider p, JWTClaimsSet.Builder b, boolean rogue)
            throws Exception {
        var jwt =
                new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256)
                                .keyID(p.key.get().getKeyID())
                                .type(new JOSEObjectType("logout+jwt"))
                                .build(),
                        b.build());
        jwt.sign(new RSASSASigner(rogue ? p.rogue : p.key.get()));
        return jwt.serialize();
    }

    static UserLogins.Issued login(OidcLoginTest.Setup s, OidcLoginTest.Provider p, String sid) {
        p.claims.put("sid", sid);
        return s.token(s.finish(p.begin(s.first, "team", null)));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sidLogoutFencesItsRunAndConnectionPreservesOtherSsoAndPasswordAndDeduplicates(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            enable(s);
            s.bind("alice", "subject-alice");
            var password =
                    s.logins.password("team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
            var first = login(s, p, "session-a");
            var second = login(s, p, "session-b");
            var identity = s.identity(first);
            var c = f.store.create("backchannel", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "pending SSO task"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            String token = sign(p, claims(p, null, "session-a"), false);
            s.second.backchannelLogout(token);
            assertThrows(Exception.class, () -> s.identity(first));
            assertFalse(f.store.owns(binding));
            assertFalse(f.store.active(run));
            assertEquals(
                    "CANCELLED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run.id()));
            assertNotNull(s.identity(second));
            assertNotNull(s.identity(password));
            var fresh = login(s, p, "session-a");
            s.first.backchannelLogout(token);
            assertNotNull(s.identity(fresh));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_oidc_logout_event")
                            .toString()
                            .contains("session-a"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void subjectLogoutSpansTenantsButOnlyRevokesMatchingOidcSessions(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            enable(s);
            s.bind("alice", "subject-alice");
            var first = login(s, p, "a");
            var org = s.base.organization;
            org.organization("second", true);
            org.role("second", "member", UserAccessPolicyTest.FULL, null);
            var account =
                    s.logins.create(
                            "second",
                            new UserLogins.Created(
                                    "alice",
                                    "Alice",
                                    UserLoginsTest.PASSWORD,
                                    false,
                                    Set.of("member")),
                            "admin");
            s.logins.updateOidcBinding(
                    "second",
                    account.userId(),
                    new UserLogins.OidcBindingUpdate(account.revision(), "subject-alice"),
                    "admin");
            var other = s.token(s.finish(p.begin(s.first, "second", null)));
            var password =
                    s.logins.password("second", "alice", UserLoginsTest.PASSWORD, "fixture", null);
            s.second.backchannelLogout(sign(p, claims(p, "subject-alice", null), false));
            assertThrows(Exception.class, () -> s.identity(first));
            assertThrows(Exception.class, () -> s.identity(other));
            assertNotNull(s.identity(password));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void invalidTokensAndIdTokensCannotCauseLogoutAndFeatureIsDisabledByDefault(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            s.bind("alice", "subject-alice");
            var active = login(s, p, "a");
            String valid = sign(p, claims(p, "subject-alice", null), false);
            assertEquals(
                    404,
                    assertThrows(UserLogins.Rejected.class, () -> s.first.backchannelLogout(valid))
                            .status);
            enable(s);
            var invalid = new ArrayList<String>();
            invalid.add(sign(p, claims(p, "subject-alice", null), true));
            invalid.add(
                    sign(
                            p,
                            claims(p, "subject-alice", null).issuer("https://wrong.invalid"),
                            false));
            invalid.add(sign(p, claims(p, "subject-alice", null).audience("other-client"), false));
            invalid.add(sign(p, claims(p, null, null), false));
            invalid.add(
                    sign(p, claims(p, "subject-alice", null).claim("nonce", "not-allowed"), false));
            invalid.add(sign(p, claims(p, "subject-alice", null).claim("events", Map.of()), false));
            invalid.add(sign(p, claims(p, "subject-alice", null).expirationTime(null), false));
            invalid.add(sign(p, claims(p, "subject-alice", null).issueTime(new Date(1)), false));
            invalid.add(sign(p, claims(p, "subject-alice", null).jwtID(null), false));
            invalid.add(sign(p, claims(p, "subject-alice", null).issueTime(null), false));
            invalid.add(
                    sign(
                            p,
                            claims(p, "subject-alice", null)
                                    .issueTime(new Date(System.currentTimeMillis() + 60000)),
                            false));
            invalid.add(
                    sign(p, claims(p, "subject-alice", null).expirationTime(new Date(1)), false));
            invalid.add(
                    sign(
                            p,
                            claims(p, "subject-alice", null)
                                    .claim(
                                            "events",
                                            Map.of(
                                                    "http://schemas.openid.net/event/backchannel-logout",
                                                    "invalid")),
                            false));
            invalid.add(p.lastIdToken);
            for (String token : invalid) {
                assertEquals(
                        400,
                        assertThrows(
                                        UserLogins.Rejected.class,
                                        () -> s.first.backchannelLogout(token))
                                .status);
                assertNotNull(s.identity(active));
            }
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void parallelDeliveryIsIdempotentAcrossNodes(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            enable(s);
            s.bind("alice", "subject-alice");
            var active = login(s, p, "a");
            String token = sign(p, claims(p, "subject-alice", null), false);
            var jobs = new ArrayList<Future<?>>();
            var gate = new CountDownLatch(1);
            for (int i = 0; i < 8; i++) {
                var node = i % 2 == 0 ? s.first : s.second;
                jobs.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    node.backchannelLogout(token);
                                    return null;
                                }));
            }
            gate.countDown();
            for (var job : jobs) job.get(15, TimeUnit.SECONDS);
            assertThrows(Exception.class, () -> s.identity(active));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='oidc_backchannel_logout'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void subjectAndSidMustBothMatchAndAuditFailureRollsBackRevocation(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            enable(s);
            s.bind("alice", "subject-alice");
            var active = login(s, p, "a");
            var identity = s.identity(active);
            var c = f.store.create("rollback", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "pending"),
                                            identity)
                                    .runId(),
                            "worker",
                            30000);
            s.first.backchannelLogout(sign(p, claims(p, "other-subject", "a"), false));
            assertNotNull(s.identity(active));
            var original =
                    (org.streamagent.domain.admin.AdminAudit)
                            ReflectionTestUtils.getField(s.logins, "audit");
            var audit = org.mockito.Mockito.spy(original);
            var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
            org.mockito.Mockito.doAnswer(
                            call -> {
                                if (fail.getAndSet(false))
                                    throw new IllegalStateException("fixture audit failure");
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
            String token = sign(p, claims(p, "subject-alice", "a"), false);
            assertEquals(
                    503,
                    assertThrows(UserLogins.Rejected.class, () -> s.second.backchannelLogout(token))
                            .status);
            assertNotNull(s.identity(active));
            assertTrue(f.store.owns(binding));
            assertTrue(f.store.active(run));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class));
            s.first.backchannelLogout(token);
            assertThrows(Exception.class, () -> s.identity(active));
            assertFalse(f.store.active(run));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationPreservesExistingOidcLoginAndAddsNullableSid(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider()) {
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .cleanDisabled(false)
                    .load()
                    .clean();
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .target("26")
                    .load()
                    .migrate();
            try (var s = new OidcLoginTest.Setup(f, p)) {
                var account =
                        s.logins.create(
                                "team",
                                new UserLogins.Created(
                                        "alice",
                                        "Alice",
                                        UserLoginsTest.PASSWORD,
                                        false,
                                        Set.of("member")),
                                "admin");
                f.db.update(
                        "INSERT INTO"
                            + " agent_oidc_binding(tenant_id,user_id,provider_key,subject_hash,subject_value)"
                            + " VALUES('team',?,?,?,?)",
                        account.userId(),
                        s.settings.providerKey(),
                        OidcLoginTest.hash("subject-alice"),
                        "subject-alice");
                String cookie = "a".repeat(43), id = UUID.randomUUID().toString();
                long at = f.store.now();
                java.util.function.Function<String, String> hash =
                        value -> {
                            try {
                                return HexFormat.of()
                                        .formatHex(
                                                java.security.MessageDigest.getInstance("SHA-256")
                                                        .digest(
                                                                value.getBytes(
                                                                        java.nio.charset
                                                                                .StandardCharsets
                                                                                .UTF_8)));
                            } catch (Exception ex) {
                                throw new RuntimeException(ex);
                            }
                        };
                f.db.update(
                        "INSERT INTO"
                            + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source,provider_key,subject_hash)"
                            + " VALUES(?,?,?,'team',?,1,0,?,?,'oidc',?,?)",
                        id,
                        hash.apply(cookie),
                        "csrf",
                        account.userId(),
                        at + 60000,
                        at,
                        s.settings.providerKey(),
                        hash.apply("subject-alice"));
                var before =
                        f.db.queryForMap(
                                "SELECT * FROM agent_login_session WHERE session_id=?", id);
                org.flywaydb.core.Flyway.configure()
                        .dataSource(f.db.getDataSource())
                        .load()
                        .migrate();
                var after =
                        f.db.queryForMap(
                                "SELECT * FROM agent_login_session WHERE session_id=?", id);
                assertNull(after.remove("sid_hash"));
                assertEquals(before, after);
                assertEquals(account.userId(), s.logins.cookie(cookie).user());
                enable(s);
                s.first.backchannelLogout(sign(p, claims(p, "subject-alice", null), false));
                assertEquals(
                        401,
                        assertThrows(UserLogins.Rejected.class, () -> s.logins.cookie(cookie))
                                .status);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void aConsumedFlowCannotGrantLoginAfterItsDeadlinePassesDuringExchange(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            s.bind("alice", "subject-alice");
            var attempt = p.begin(s.first, "team", null);
            long at = f.store.now();
            f.db.update(
                    "UPDATE agent_oidc_flow SET created_at=?,expires_at=?",
                    at - OidcLogin.FLOW_TTL_MS + 1000,
                    at + 1000);
            p.exchangeEntered = new CountDownLatch(1);
            p.exchangeRelease = new CountDownLatch(1);
            var exchange = threads.submit(() -> s.finish(attempt));
            try {
                assertTrue(p.exchangeEntered.await(5, TimeUnit.SECONDS));
                Thread.sleep(1200);
            } finally {
                p.exchangeRelease.countDown();
            }
            var failure =
                    assertThrows(ExecutionException.class, () -> exchange.get(5, TimeUnit.SECONDS));
            assertInstanceOf(UserLogins.Rejected.class, failure.getCause());
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void verifiedIdTokenCannotGrantLoginAfterExpiringWhileWaitingForTheLifecycleLock(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            s.bind("alice", "subject-alice");
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var waiting = new CountDownLatch(1);
            var database = org.mockito.Mockito.spy(f.db);
            org.mockito.Mockito.doAnswer(
                            call -> {
                                waiting.countDown();
                                return call.callRealMethod();
                            })
                    .when(database)
                    .queryForList(
                            "SELECT lock_id FROM agent_oidc_logout_lock WHERE lock_id=1 FOR"
                                    + " UPDATE");
            ReflectionTestUtils.setField(s.logins, "db", database);
            var owner =
                    threads.submit(
                            () ->
                                    f.store.transaction(
                                            () -> {
                                                f.db.queryForList(
                                                        "SELECT lock_id FROM agent_oidc_logout_lock"
                                                                + " WHERE lock_id=1 FOR UPDATE");
                                                locked.countDown();
                                                try {
                                                    assertTrue(release.await(15, TimeUnit.SECONDS));
                                                } catch (InterruptedException ex) {
                                                    throw new RuntimeException(ex);
                                                }
                                                return null;
                                            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            long expires = f.store.now() + 5000;
            p.claims.put("exp", new Date(expires));
            var attempt = p.begin(s.first, "team", null);
            var exchange = threads.submit(() -> s.finish(attempt));
            try {
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
                Thread.sleep(Math.max(1, expires - f.store.now() + 50));
            } finally {
                release.countDown();
            }
            owner.get(5, TimeUnit.SECONDS);
            var failure =
                    assertThrows(ExecutionException.class, () -> exchange.get(5, TimeUnit.SECONDS));
            assertInstanceOf(UserLogins.Rejected.class, failure.getCause());
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void logoutTombstoneBlocksAnOlderIdTokenFinishingAfterTheEvent(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            enable(s);
            s.bind("alice", "subject-alice");
            var pending = p.begin(s.first, "team", null);
            p.claims.put("sid", "a");
            p.claims.put("iat", new Date(System.currentTimeMillis() - 2000));
            s.first.backchannelLogout(sign(p, claims(p, null, "a"), false));
            assertEquals(
                    401, assertThrows(UserLogins.Rejected.class, () -> s.finish(pending)).status);
            p.claims.put("iat", new Date(System.currentTimeMillis() + 2000));
            assertNotNull(s.identity(login(s, p, "a")));
        }
    }
}
