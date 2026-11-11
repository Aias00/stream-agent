package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.security.CredentialHasher;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.TenantAdminAccountSettings;
import org.streamagent.domain.security.TenantAdministration;
import org.streamagent.domain.security.UserLoginSettings;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class DelegatedAccountsTest {
    static final String PASSWORD = "delegated temporary password 123",
            CHANGED = "delegated replacement password 456";

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static UserLogins.Created create(String name, String... roles) {
        return new UserLogins.Created(name, name, PASSWORD, false, Set.of(roles));
    }

    static UserLogins.Password reset(long revision) {
        return new UserLogins.Password(CHANGED, false, revision);
    }

    static String bearer(UserLogins.Issued issued) {
        return "Bearer " + issued.body().get("accessToken");
    }

    static String csrf(UserLogins.Issued issued) {
        return (String) issued.body().get("csrfToken");
    }

    @ParameterizedTest
    @MethodSource("databases")
    void explicitAccountAndCredentialCapabilitiesAreIndependentAndLegacyGrantsDoNotExpand(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            var account = s.logins.create("a", create("ordinary", "writer"), "platform");
            String jwt = s.jwt();
            s.update(true, Set.of("members", "roles", "audit"));
            assertThrows(TenantAdministration.Denied.class, () -> s.service.accounts(jwt, "", 50));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.createAccount(jwt, create("blocked", "writer")));
            assertFalse(s.service.grant("a", "admin").capabilities().contains("accounts"));
            s.update(true, Set.of("accounts"));
            assertNotNull(s.service.accounts(jwt, "", 50));
            var detail = s.service.account(jwt, account.userId());
            assertEquals(true, detail.get("editable"));
            assertEquals(false, detail.get("canResetPassword"));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.resetPassword(
                                    jwt, account.userId(), reset(account.revision())));
            s.update(true, Set.of("credentials"));
            detail = s.service.account(jwt, account.userId());
            assertEquals(false, detail.get("editable"));
            assertEquals(true, detail.get("canResetPassword"));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.createAccount(jwt, create("blocked", "writer")));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.updateAccount(
                                    jwt, account.userId(), account.revision(), "x", false));
            assertThrows(TenantAdministration.Denied.class, () -> s.service.roles(jwt));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void creationAndResetAlwaysRequirePasswordChangeAndRevokeExistingLoginRunAndToolState(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            String jwt = s.jwt();
            var account = s.service.createAccount(jwt, create("ordinary", "writer"));
            assertTrue(account.passwordChangeRequired());
            assertEquals(Set.of("writer"), s.org.member("a", account.userId()).roleIds());
            assertEquals(0, s.service.grant("a", account.userId()).revision());
            var initial = s.logins.password("a", "ordinary", PASSWORD, "fixture", null);
            assertEquals(true, initial.body().get("passwordChangeRequired"));
            assertFalse(initial.body().containsKey("accessToken"));
            var changed =
                    s.logins.changePassword(
                            initial.cookie(), csrf(initial), PASSWORD, CHANGED, "fixture", null);
            var identity = s.s.security.currentIdentity(bearer(changed));
            var c = f.store.create("account-reset-work", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "work"), identity)
                                    .runId(),
                            "worker",
                            30000);
            var ledger = new ToolLedger(f.db, f.store);
            ledger.start(run, 1, "fixture_call", "fixture", "{}", "schema", true);
            var before = s.logins.account("a", account.userId());
            var result =
                    s.service.resetPassword(
                            jwt,
                            account.userId(),
                            new UserLogins.Password(PASSWORD, false, before.revision()));
            assertTrue(result.passwordChangeRequired());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.s.security.currentIdentity(bearer(changed)));
            assertFalse(f.store.owns(binding));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertEquals(
                    "UNKNOWN", ledger.calls(run.sessionId(), run.id()).getFirst().get("status"));
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.logins.password("a", "ordinary", CHANGED, "fixture", null));
            assertEquals(
                    true,
                    s.logins
                            .password("a", "ordinary", PASSWORD, "fixture", null)
                            .body()
                            .get("passwordChangeRequired"));
            String records =
                    f.db.queryForList("SELECT details_json FROM agent_admin_audit").toString();
            assertFalse(records.contains(PASSWORD));
            assertFalse(records.contains(CHANGED));
            assertTrue(records.contains("account_password"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cannotTakeOverAdministratorsWiderRolesPasswordlessOrForeignTenantAccounts(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            String jwt = s.jwt();
            var protectedAccount = s.logins.create("a", create("protected", "reader"), "platform");
            s.service.updateGrant(
                    "a",
                    new TenantAdministration.Grant(
                            protectedAccount.userId(), 0, false, Set.of(), Set.of(), Set.of(), 0),
                    "platform");
            for (var account :
                    List.of(
                            protectedAccount,
                            s.logins.create("a", create("powerful", "wide"), "platform"),
                            s.logins.create("a", create("wildcard", "all_agents"), "platform"))) {
                assertEquals(false, s.service.account(jwt, account.userId()).get("editable"));
                assertEquals(
                        false, s.service.account(jwt, account.userId()).get("canResetPassword"));
                assertThrows(
                        TenantAdministration.Denied.class,
                        () ->
                                s.service.updateAccount(
                                        jwt,
                                        account.userId(),
                                        account.revision(),
                                        "takeover",
                                        false));
                assertThrows(
                        TenantAdministration.Denied.class,
                        () ->
                                s.service.resetPassword(
                                        jwt, account.userId(), reset(account.revision())));
            }
            var passwordless =
                    s.logins.create(
                            "a",
                            new UserLogins.Created(
                                    "sso-only", "SSO", null, false, Set.of("writer")),
                            "platform");
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.resetPassword(
                                    jwt, passwordless.userId(), reset(passwordless.revision())));
            assertFalse(s.logins.account("a", passwordless.userId()).hasPassword());
            var foreign = s.logins.create("other", create("foreign", "writer"), "platform");
            assertThrows(UserLogins.Missing.class, () -> s.service.account(jwt, foreign.userId()));
            assertThrows(
                    UserLogins.Missing.class,
                    () ->
                            s.service.resetPassword(
                                    jwt, foreign.userId(), reset(foreign.revision())));
            for (String role : List.of("administrator", "wide", "all_agents"))
                assertThrows(
                        TenantAdministration.Denied.class,
                        () -> s.service.createAccount(jwt, create("invalid", "" + role)));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disablingAccountRevokesTokensAndReenablingDoesNotRestoreOldSessionsOrDisabledMembership(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            var account = s.logins.create("a", create("ordinary", "writer"), "platform");
            var issued = s.logins.password("a", "ordinary", PASSWORD, "fixture", null);
            String jwt = s.jwt();
            var disabled =
                    s.service.updateAccount(
                            jwt, account.userId(), account.revision(), "new name", false);
            assertFalse(disabled.enabled());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.s.security.currentIdentity(bearer(issued)));
            var enabled =
                    s.service.updateAccount(
                            jwt, account.userId(), disabled.revision(), "new name", true);
            assertTrue(enabled.enabled());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.s.security.currentIdentity(bearer(issued)));
            var member = s.org.member("a", account.userId());
            s.org.updateMember(
                    "a",
                    new OrganizationAccess.Member(
                            member.userId(),
                            member.revision(),
                            member.displayName(),
                            false,
                            member.roleIds(),
                            0),
                    "platform");
            s.service.updateAccount(jwt, account.userId(), enabled.revision(), "name", true);
            assertFalse(s.org.member("a", account.userId()).enabled());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.logins.password("a", "ordinary", PASSWORD, "fixture", null));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void hashingHoldsNoTenantLockAndRechecksRevocationAndProtectionBeforeCommit(String backend)
            throws Exception {
        for (String mode :
                List.of("create_revoke", "reset_revoke", "reset_protect", "create_role_protect")) {
            try (var f = new DurableStoreTest.Fixture(backend);
                    var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var s = new TenantAdministrationTest.Setup(f, true, true);
                var target = s.logins.create("a", create("ordinary", "writer"), "platform");
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var hasher = mock(CredentialHasher.class);
                when(hasher.encode(anyString()))
                        .thenAnswer(
                                call -> {
                                    assertFalse(
                                            TransactionSynchronizationManager
                                                    .isActualTransactionActive());
                                    entered.countDown();
                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                    return "never-persist-this-hash";
                                });
                ReflectionTestUtils.setField(s.logins, "hasher", hasher);
                var attempt =
                        threads.submit(
                                () ->
                                        mode.startsWith("create")
                                                ? s.service.createAccount(
                                                        s.jwt(), create("delayed", "writer"))
                                                : s.service.resetPassword(
                                                        s.jwt(),
                                                        target.userId(),
                                                        reset(target.revision())));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var revoke =
                        threads.submit(
                                () -> {
                                    if (mode.endsWith("revoke"))
                                        s.update(false, TenantAdministration.CAPABILITIES);
                                    else if (mode.equals("reset_protect"))
                                        s.service.updateGrant(
                                                "a",
                                                new TenantAdministration.Grant(
                                                        target.userId(),
                                                        0,
                                                        false,
                                                        Set.of(),
                                                        Set.of(),
                                                        Set.of(),
                                                        0),
                                                "platform");
                                    else {
                                        s.org.updateMember(
                                                "a",
                                                TenantAdministrationTest.member(
                                                        "peer", 0, true, "writer"),
                                                "platform");
                                        s.service.updateGrant(
                                                "a",
                                                new TenantAdministration.Grant(
                                                        "peer", 0, false, Set.of(), Set.of(),
                                                        Set.of(), 0),
                                                "platform");
                                    }
                                });
                try {
                    revoke.get(2, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
                var failure =
                        assertThrows(
                                ExecutionException.class, () -> attempt.get(5, TimeUnit.SECONDS));
                assertInstanceOf(TenantAdministration.Denied.class, failure.getCause());
                assertEquals(target, s.logins.account("a", target.userId()));
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_user_account", Integer.class));
                assertFalse(
                        f.db.queryForList("SELECT password_hash FROM agent_user_account")
                                .toString()
                                .contains("never-persist-this-hash"));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sharedCredentialAttemptLimitsSpanNodesAdminsAndFailedOperations(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            ReflectionTestUtils.setField(
                    s.service, "accountSettings", new TenantAdminAccountSettings(1, 2));
            s.service.createAccount(s.jwt(), create("first", "writer"));
            // A second login service has its own hasher and no process-local rate state.
            var settings = new UserLoginSettings(true, false, "", 30000, 60000, 4, 12, 120);
            var second =
                    new UserLogins(
                            f.db,
                            f.store,
                            s.s.governance,
                            s.org,
                            s.s.policy,
                            s.s.audit,
                            new CredentialHasher(settings),
                            settings,
                            s.s.json);
            ReflectionTestUtils.setField(s.service, "logins", second);
            assertEquals(
                    429,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.service.createAccount(
                                                    s.jwt(), create("limited", "writer")))
                            .status);
            for (String user : List.of("peer", "third")) {
                s.org.updateMember(
                        "a",
                        TenantAdministrationTest.member(user, 0, true, "administrator"),
                        "platform");
                s.service.updateGrant(
                        "a",
                        new TenantAdministration.Grant(
                                user,
                                0,
                                true,
                                Set.of("accounts"),
                                TenantAdministrationTest.ENVELOPE,
                                Set.of("default"),
                                0),
                        "platform");
            }
            assertThrows(
                    UserLogins.Conflict.class,
                    () -> s.service.createAccount(s.jwt("a", "peer"), create("first", "writer")));
            assertEquals(
                    429,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.service.createAccount(
                                                    s.jwt("a", "third"),
                                                    create("tenant_limited", "writer")))
                            .status);
            f.db.update("UPDATE agent_login_throttle SET window_start=window_start-60001");
            assertNotNull(s.service.createAccount(s.jwt(), create("recovered", "writer")));
            assertEquals(
                    2,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void auditFailureRollsBackCreationPasswordChangeRevocationAndTaskCancellation(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            var target = s.logins.create("a", create("ordinary", "writer"), "platform");
            var issued = s.logins.password("a", "ordinary", PASSWORD, "fixture", null);
            var identity = s.s.security.currentIdentity(bearer(issued));
            var c = f.store.create("audit-account-work", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "work"), identity)
                                    .runId(),
                            "worker",
                            30000);
            String hash =
                    f.db.queryForObject(
                            "SELECT password_hash FROM agent_user_account WHERE user_id=?",
                            String.class,
                            target.userId());
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () -> s.service.createAccount(s.jwt(), create("rollback", "writer")));
            assertEquals(
                    1,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Integer.class));
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () ->
                            s.service.resetPassword(
                                    s.jwt(), target.userId(), reset(target.revision())));
            assertEquals(
                    hash,
                    f.db.queryForObject(
                            "SELECT password_hash FROM agent_user_account WHERE user_id=?",
                            String.class,
                            target.userId()));
            assertEquals(target, s.logins.account("a", target.userId()));
            assertNotNull(s.s.security.currentIdentity(bearer(issued)));
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(binding));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledLoginFeatureAndMissingCapabilitiesRejectBeforeHashOrAdmission(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, false);
            var hasher = mock(CredentialHasher.class);
            ReflectionTestUtils.setField(s.logins, "hasher", hasher);
            assertEquals(
                    409,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.service.createAccount(
                                                    s.jwt(), create("disabled", "writer")))
                            .status);
            s.update(true, Set.of("members"));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.createAccount(s.jwt(), create("ungranted", "writer")));
            verifyNoInteractions(hasher);
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_throttle", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void
            dualIdentityResetRevokesBothSessionsButKeepsExplicitSsoBindingAndPasswordOnlyChangeRequirement(
                    String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new OidcLoginTest.Provider()) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            var settings =
                    new UserLoginSettings(
                            true, false, "http://127.0.0.1:8080", 30000, 60000, 4, 12, 120);
            var logins =
                    new UserLogins(
                            f.db,
                            f.store,
                            s.s.governance,
                            s.org,
                            s.s.policy,
                            s.s.audit,
                            new CredentialHasher(settings),
                            settings,
                            s.s.json);
            ReflectionTestUtils.setField(logins, "oidc", provider.settings());
            logins.validateOidc();
            ReflectionTestUtils.setField(s.service, "logins", logins);
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("logins", logins);
            ReflectionTestUtils.setField(
                    s.s.security, "logins", beans.getBeanProvider(UserLogins.class));
            var account = logins.create("a", create("dual", "writer"), "platform");
            logins.updateOidcBinding(
                    "a",
                    account.userId(),
                    new UserLogins.OidcBindingUpdate(account.revision(), "subject-alice"),
                    "platform");
            account = logins.account("a", account.userId());
            var oidc = new OidcLogin(provider.settings(), logins, f.db, f.store, s.s.json);
            try {
                var local = logins.password("a", "dual", PASSWORD, "fixture", null);
                var attempt = provider.begin(oidc, "a", null);
                var cookie =
                        oidc.complete(
                                attempt.state(), attempt.browser(), attempt.code(), null, false);
                var federated =
                        logins.token(cookie.cookie(), logins.cookie(cookie.cookie()).csrf(), null);
                var reset =
                        s.service.resetPassword(
                                s.jwt(), account.userId(), reset(account.revision()));
                assertTrue(reset.passwordChangeRequired());
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> s.s.security.currentIdentity(bearer(local)));
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> s.s.security.currentIdentity(bearer(federated)));
                assertEquals("subject-alice", logins.oidcBinding("a", account.userId()).subject());
                var next = provider.begin(oidc, "a", null);
                var nextCookie =
                        oidc.complete(next.state(), next.browser(), next.code(), null, false);
                var nextToken =
                        logins.token(
                                nextCookie.cookie(),
                                logins.cookie(nextCookie.cookie()).csrf(),
                                null);
                assertNotNull(s.s.security.currentIdentity(bearer(nextToken)));
                var password = logins.password("a", "dual", CHANGED, "fixture", null);
                assertEquals(true, password.body().get("passwordChangeRequired"));
                assertFalse(password.body().containsKey("accessToken"));
            } finally {
                oidc.close();
            }
        }
    }
}
