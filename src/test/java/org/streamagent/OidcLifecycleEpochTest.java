package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.UserLogins;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class OidcLifecycleEpochTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void consumedFlowsCannotIssueAfterIdentityDisableReenableOrCredentialChanges(String backend)
            throws Exception {
        for (String change : List.of("account", "member", "organization", "binding", "password"))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var p = new OidcLoginTest.Provider();
                    var s = new OidcLoginTest.Setup(f, p);
                    var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var account = s.bind("alice", "subject-alice");
                var attempt = p.begin(s.first, "team", null);
                p.exchangeEntered = new CountDownLatch(1);
                p.exchangeRelease = new CountDownLatch(1);
                var pending = threads.submit(() -> s.finish(attempt));
                try {
                    assertTrue(p.exchangeEntered.await(5, TimeUnit.SECONDS));
                    var org = s.base.organization.org;
                    switch (change) {
                        case "account" -> {
                            var disabled =
                                    s.logins.update(
                                            "team",
                                            account.userId(),
                                            account.revision(),
                                            account.displayName(),
                                            false,
                                            "admin");
                            s.logins.update(
                                    "team",
                                    account.userId(),
                                    disabled.revision(),
                                    disabled.displayName(),
                                    true,
                                    "admin");
                        }
                        case "member" -> {
                            var old = org.member("team", account.userId());
                            var disabled =
                                    org.updateMember(
                                            "team",
                                            new OrganizationAccess.Member(
                                                    old.userId(),
                                                    old.revision(),
                                                    old.displayName(),
                                                    false,
                                                    old.roleIds(),
                                                    0),
                                            "admin");
                            org.updateMember(
                                    "team",
                                    new OrganizationAccess.Member(
                                            old.userId(),
                                            disabled.revision(),
                                            old.displayName(),
                                            true,
                                            old.roleIds(),
                                            0),
                                    "admin");
                        }
                        case "organization" -> {
                            var old = org.organization("team");
                            var disabled =
                                    org.update(
                                            new OrganizationAccess.Organization(
                                                    "team",
                                                    old.revision(),
                                                    old.name(),
                                                    old.managed(),
                                                    false,
                                                    0),
                                            "admin");
                            org.update(
                                    new OrganizationAccess.Organization(
                                            "team",
                                            disabled.revision(),
                                            old.name(),
                                            old.managed(),
                                            true,
                                            0),
                                    "admin");
                        }
                        case "binding" -> {
                            s.logins.updateOidcBinding(
                                    "team",
                                    account.userId(),
                                    new UserLogins.OidcBindingUpdate(
                                            account.revision(), "other-subject"),
                                    "admin");
                            var current = s.logins.account("team", account.userId());
                            s.logins.updateOidcBinding(
                                    "team",
                                    account.userId(),
                                    new UserLogins.OidcBindingUpdate(
                                            current.revision(), "subject-alice"),
                                    "admin");
                        }
                        case "password" ->
                                s.logins.resetPassword(
                                        "team",
                                        account.userId(),
                                        new UserLogins.Password(
                                                UserLoginsTest.CHANGED, true, account.revision()),
                                        "admin");
                    }
                } finally {
                    p.exchangeRelease.countDown();
                }
                var failure =
                        assertThrows(
                                ExecutionException.class,
                                () -> pending.get(5, TimeUnit.SECONDS),
                                "old flow survived " + change);
                assertInstanceOf(UserLogins.Rejected.class, failure.getCause());
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_login_session", Integer.class));
                p.exchangeEntered = null;
                assertNotNull(s.identity(s.token(s.finish(p.begin(s.first, "team", null)))));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unrelatedAccountsAndTenantsKeepTheirPendingFlows(String backend) throws Exception {
        for (boolean otherTenant : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var p = new OidcLoginTest.Provider();
                    var s = new OidcLoginTest.Setup(f, p);
                    var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var alice = s.bind("alice", "subject-alice");
                String changedTenant = otherTenant ? "other" : "team";
                UserLogins.Account changed;
                if (otherTenant) {
                    var org = s.base.organization;
                    org.organization("other", true);
                    org.role("other", "member", UserAccessPolicyTest.FULL, null);
                    changed =
                            s.logins.create(
                                    "other",
                                    new UserLogins.Created(
                                            "bob",
                                            "Bob",
                                            UserLoginsTest.PASSWORD,
                                            false,
                                            Set.of("member")),
                                    "admin");
                } else changed = s.bind("bob", "subject-bob");
                var attempt = p.begin(s.first, "team", null);
                p.exchangeEntered = new CountDownLatch(1);
                p.exchangeRelease = new CountDownLatch(1);
                var pending = threads.submit(() -> s.finish(attempt));
                try {
                    assertTrue(p.exchangeEntered.await(5, TimeUnit.SECONDS));
                    var disabled =
                            s.logins.update(
                                    changedTenant,
                                    changed.userId(),
                                    changed.revision(),
                                    changed.displayName(),
                                    false,
                                    "admin");
                    s.logins.update(
                            changedTenant,
                            changed.userId(),
                            disabled.revision(),
                            disabled.displayName(),
                            true,
                            "admin");
                } finally {
                    p.exchangeRelease.countDown();
                }
                assertEquals(
                        alice.userId(),
                        s.identity(s.token(pending.get(5, TimeUnit.SECONDS))).user());
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void auditFailureRollsBackEpochAndKeepsThePendingFlowValid(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var account = s.bind("alice", "subject-alice");
            var before =
                    f.db.queryForMap(
                            "SELECT auth_epoch,enabled FROM agent_user_account WHERE user_id=?",
                            account.userId());
            var attempt = p.begin(s.first, "team", null);
            p.exchangeEntered = new CountDownLatch(1);
            p.exchangeRelease = new CountDownLatch(1);
            var pending = threads.submit(() -> s.finish(attempt));
            var original =
                    (org.streamagent.domain.admin.AdminAudit)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    s.logins, "audit");
            var audit = org.mockito.Mockito.spy(original);
            org.mockito.Mockito.doThrow(new IllegalStateException("fixture audit failure"))
                    .when(audit)
                    .record(
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.eq("account_updated"),
                            org.mockito.ArgumentMatchers.anyMap());
            org.springframework.test.util.ReflectionTestUtils.setField(s.logins, "audit", audit);
            try {
                assertTrue(p.exchangeEntered.await(5, TimeUnit.SECONDS));
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                s.logins.update(
                                        "team",
                                        account.userId(),
                                        account.revision(),
                                        account.displayName(),
                                        false,
                                        "admin"));
                assertEquals(
                        before,
                        f.db.queryForMap(
                                "SELECT auth_epoch,enabled FROM agent_user_account WHERE user_id=?",
                                account.userId()));
            } finally {
                p.exchangeRelease.countDown();
            }
            assertNotNull(s.identity(s.token(pending.get(5, TimeUnit.SECONDS))));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void organizationChangesFenceFlowsWithoutRewritingAccounts(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            s.bind("alice", "subject-alice");
            s.bind("bob", "subject-bob");
            var before =
                    f.db.queryForList(
                            "SELECT user_id,auth_epoch FROM agent_user_account WHERE"
                                    + " tenant_id='team' ORDER BY user_id");
            var old = s.base.organization.org.organization("team");
            s.base.organization.org.update(
                    new OrganizationAccess.Organization(
                            "team", old.revision(), old.name(), old.managed(), false, 0),
                    "admin");
            assertEquals(
                    before,
                    f.db.queryForList(
                            "SELECT user_id,auth_epoch FROM agent_user_account WHERE"
                                    + " tenant_id='team' ORDER BY user_id"));
            long floor =
                    f.db.queryForObject(
                            "SELECT auth_epoch FROM agent_tenant_policy WHERE tenant_id='team'",
                            Long.class);
            assertTrue(floor > 0);
            for (var row : before) assertTrue(floor > ((Number) row.get("auth_epoch")).longValue());
        }
    }

    static OidcLoginTest.Attempt legacyFlow(
            DurableStoreTest.Fixture f, OidcLoginTest.Setup s, OidcLoginTest.Provider p, char seed)
            throws Exception {
        String state = String.valueOf(seed).repeat(43),
                browser = String.valueOf((char) (seed + 1)).repeat(43),
                nonce = "nonce-" + seed,
                verifier = String.valueOf(seed).repeat(43),
                code = UUID.randomUUID().toString();
        long at = f.store.now();
        var parameters =
                Map.of(
                        "nonce",
                        nonce,
                        "redirect_uri",
                        s.logins.settings().publicOrigin() + "/api/login/oidc/callback",
                        "code_challenge",
                        Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(
                                        java.security.MessageDigest.getInstance("SHA-256")
                                                .digest(
                                                        verifier.getBytes(
                                                                java.nio.charset.StandardCharsets
                                                                        .US_ASCII))));
        p.codes.put(code, parameters);
        f.db.update(
                "INSERT INTO"
                    + " agent_oidc_flow(state_hash,browser_hash,tenant_id,provider_key,configuration_key,expected_account_key,nonce_hash,code_verifier,created_at,expires_at)"
                    + " VALUES(?,?,'team',?,?,NULL,?,?,?,?)",
                OidcLoginTest.hash(state),
                OidcLoginTest.hash(browser),
                s.settings.providerKey(),
                s.settings.configurationKey(s.logins.settings().publicOrigin()),
                OidcLoginTest.hash(nonce),
                verifier,
                at,
                at + OidcLogin.FLOW_TTL_MS);
        return new OidcLoginTest.Attempt(state, browser, code, parameters);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationPreservesLoginsAndLegacyFlowsUntilAnIdentityChange(String backend)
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
                    .target("27")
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
                var password =
                        s.logins.password(
                                "team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
                var valid = legacyFlow(f, s, p, 'a');
                var stale = legacyFlow(f, s, p, 'c');
                assertEquals(
                        1,
                        org.flywaydb.core.Flyway.configure()
                                .dataSource(f.db.getDataSource())
                                .target("28")
                                .load()
                                .migrate()
                                .migrationsExecuted);
                assertNotNull(s.identity(password));
                assertNotNull(s.identity(s.token(s.finish(valid))));
                var disabled =
                        s.logins.update(
                                "team",
                                account.userId(),
                                account.revision(),
                                account.displayName(),
                                false,
                                "admin");
                s.logins.update(
                        "team",
                        account.userId(),
                        disabled.revision(),
                        disabled.displayName(),
                        true,
                        "admin");
                assertThrows(UserLogins.Rejected.class, () -> s.finish(stale));
                assertThrows(Exception.class, () -> s.identity(password));
                assertNotNull(s.identity(s.token(s.finish(p.begin(s.first, "team", null)))));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unknownTenantFlowDoesNotCreatePersistentPolicyState(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var p = new OidcLoginTest.Provider();
                var s = new OidcLoginTest.Setup(f, p)) {
            int before =
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_tenant_policy", Integer.class);
            var attempt = p.begin(s.first, "unknown", null);
            assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt));
            assertEquals(
                    before,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_tenant_policy", Integer.class));
        }
    }
}
