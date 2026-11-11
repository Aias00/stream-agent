package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.AccountInvitations;
import org.streamagent.domain.security.CredentialHasher;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.TenantAdministration;
import org.streamagent.domain.security.UserLogins;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class AccountInvitationsTest {
    @ParameterizedTest
    @MethodSource("databases")
    void pendingInvitationBudgetRejectsNewProfilesButAllowsReissueAndExpiry(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserLoginsTest.Setup(f);
            var invites = service(f, s);
            var first = invites.create("team", DRAFT, "platform");
            var metadata =
                    f.db.queryForMap(
                            "SELECT invitation_roles_hash,invitation_expires FROM"
                                    + " agent_user_account WHERE user_id=?",
                            first.account().userId());
            var members = new ArrayList<Object[]>();
            var accounts = new ArrayList<Object[]>();
            var roles = new ArrayList<Object[]>();
            for (int i = 1; i < 1000; i++) {
                String user = "account:pending-" + i;
                members.add(new Object[] {user});
                roles.add(new Object[] {user});
                accounts.add(
                        new Object[] {
                            user,
                            "pending-" + i,
                            String.format(Locale.ROOT, "%064x", i),
                            metadata.get("invitation_expires"),
                            metadata.get("invitation_roles_hash")
                        });
            }
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_org_member(tenant_id,user_id,revision,display_name,enabled,updated_at)"
                        + " VALUES('team',?,1,'Pending',1,0)",
                    members);
            f.db.batchUpdate(
                    "INSERT INTO agent_org_member_role(tenant_id,user_id,role_id)"
                            + " VALUES('team',?,'member')",
                    roles);
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_user_account(tenant_id,user_id,login_name,revision,display_name,enabled,password_hash,password_revision,password_change_required,updated_at,invitation_hash,invitation_expires,invitation_revision,invitation_member_revision,invitation_org_revision,invitation_roles_hash)"
                        + " VALUES('team',?,?,1,'Pending',1,NULL,1,0,0,?,?,1,1,1,?)",
                    accounts);
            assertEquals(
                    "invitation_limit",
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            invites.create(
                                                    "team",
                                                    new AccountInvitations.Draft(
                                                            "blocked", "Blocked", Set.of("member")),
                                                    "platform"))
                            .code);
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_account WHERE login_name='blocked'",
                            Integer.class));
            assertNotNull(
                    invites.reissue(
                                    "team",
                                    first.account().userId(),
                                    first.account().revision(),
                                    "platform",
                                    null,
                                    0)
                            .token());
            f.db.update(
                    "UPDATE agent_user_account SET invitation_expires=1 WHERE"
                            + " user_id='account:pending-1'");
            assertNotNull(
                    invites.create(
                                    "team",
                                    new AccountInvitations.Draft(
                                            "nextuser", "Next", Set.of("member")),
                                    "platform")
                            .token());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void revocationOrReissueWhilePasswordHashingPreventsOldInvitationAcceptance(String backend)
            throws Exception {
        for (boolean reissue : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var s = new UserLoginsTest.Setup(f);
                var invites = service(f, s);
                var issued = invites.create("team", DRAFT, "platform");
                var hashed = new CountDownLatch(1);
                var resume = new CountDownLatch(1);
                var original = (CredentialHasher) ReflectionTestUtils.getField(s.logins, "hasher");
                var hasher = org.mockito.Mockito.spy(original);
                org.mockito.Mockito.doAnswer(
                                call -> {
                                    var result = call.callRealMethod();
                                    hashed.countDown();
                                    assertTrue(resume.await(15, TimeUnit.SECONDS));
                                    return result;
                                })
                        .when(hasher)
                        .encode(org.mockito.ArgumentMatchers.anyString());
                ReflectionTestUtils.setField(s.logins, "hasher", hasher);
                var acceptance =
                        pool.submit(
                                () ->
                                        invites.accept(
                                                issued.token(), UserLoginsTest.CHANGED, "visitor"));
                AccountInvitations.Issued replacement = null;
                try {
                    assertTrue(hashed.await(10, TimeUnit.SECONDS));
                    if (reissue)
                        replacement =
                                invites.reissue(
                                        "team",
                                        issued.account().userId(),
                                        issued.account().revision(),
                                        "platform",
                                        null,
                                        0);
                    else
                        invites.revoke(
                                "team",
                                issued.account().userId(),
                                issued.account().revision(),
                                "platform");
                } finally {
                    resume.countDown();
                }
                var error =
                        assertThrows(
                                ExecutionException.class,
                                () -> acceptance.get(10, TimeUnit.SECONDS));
                assertInstanceOf(UserLogins.Rejected.class, error.getCause());
                assertEquals("invitation_invalid", ((UserLogins.Rejected) error.getCause()).code);
                assertFalse(s.logins.account("team", issued.account().userId()).hasPassword());
                if (replacement != null) {
                    invites.accept(replacement.token(), UserLoginsTest.CHANGED, "visitor");
                    assertNotNull(
                            s.logins
                                    .password(
                                            "team",
                                            "alice",
                                            UserLoginsTest.CHANGED,
                                            "visitor",
                                            null)
                                    .body()
                                    .get("accessToken"));
                }
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void grantingAdministrationInvalidatesPendingInvitationAndRequiresPlatformReissue(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            var invites =
                    new AccountInvitations(
                            f.db, f.store, s.s.governance, s.org, s.logins, s.s.audit, s.s.json);
            var beans = new StaticListableBeanFactory();
            beans.addBean("invitations", invites);
            ReflectionTestUtils.setField(
                    s.service, "invitations", beans.getBeanProvider(AccountInvitations.class));
            var issued =
                    s.service.createInvitation(
                            s.jwt(),
                            new AccountInvitations.Draft(
                                    "newadmin", "New admin", Set.of("writer")));
            String user = issued.account().userId();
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
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(issued.token(), UserLoginsTest.CHANGED, "visitor"));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.reissueInvitation(s.jwt(), user, issued.account().revision()));
            var approved =
                    invites.reissue("a", user, issued.account().revision(), "platform", null, 0);
            invites.accept(approved.token(), UserLoginsTest.CHANGED, "visitor");
            assertNotNull(
                    s.logins
                            .password("a", "newadmin", UserLoginsTest.CHANGED, "visitor", null)
                            .body()
                            .get("accessToken"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void delegatedInvitesRespectRoleCeilingsAndRequireUnchangedIssuerAuthority(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true, true);
            var invites =
                    new AccountInvitations(
                            f.db, f.store, s.s.governance, s.org, s.logins, s.s.audit, s.s.json);
            var beans = new StaticListableBeanFactory();
            beans.addBean("invitations", invites);
            ReflectionTestUtils.setField(
                    s.service, "invitations", beans.getBeanProvider(AccountInvitations.class));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.createInvitation(
                                    s.jwt(),
                                    new AccountInvitations.Draft(
                                            "wideuser", "Too wide", Set.of("wide"))));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.createInvitation(
                                    s.jwt("a", "alice"),
                                    new AccountInvitations.Draft(
                                            "newuser", "New", Set.of("writer"))));
            var issued =
                    s.service.createInvitation(
                            s.jwt(),
                            new AccountInvitations.Draft("newuser", "New", Set.of("writer")));
            assertEquals(Set.of("writer"), s.org.member("a", issued.account().userId()).roleIds());
            s.update(false, Set.of("accounts"));
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(issued.token(), UserLoginsTest.CHANGED, "visitor"));
            assertFalse(s.logins.account("a", issued.account().userId()).hasPassword());
            s.update(true, Set.of("accounts"));
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(issued.token(), UserLoginsTest.CHANGED, "visitor"));
            var replacement =
                    s.service.reissueInvitation(
                            s.jwt(), issued.account().userId(), issued.account().revision());
            invites.accept(replacement.token(), UserLoginsTest.CHANGED, "visitor");
            assertNotNull(
                    s.logins
                            .password("a", "newuser", UserLoginsTest.CHANGED, "visitor", null)
                            .body()
                            .get("accessToken"));
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static AccountInvitations service(DurableStoreTest.Fixture f, UserLoginsTest.Setup s) {
        return new AccountInvitations(
                f.db,
                f.store,
                s.organization.base.governance,
                s.organization.org,
                s.logins,
                s.organization.base.audit,
                s.organization.base.json);
    }

    static final AccountInvitations.Draft DRAFT =
            new AccountInvitations.Draft("alice", "Alice", Set.of("member"));

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentAcceptanceSetsPasswordOnceAndNeverPersistsInvitationSecret(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new UserLoginsTest.Setup(f);
            var invites = service(f, s);
            var issued = invites.create("team", DRAFT, "platform");
            assertFalse(issued.account().hasPassword());
            assertFalse(issued.toString().contains(issued.token()));
            assertEquals("alice", invites.inspect(issued.token(), "visitor").loginName());
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_user_account")
                            .toString()
                            .contains(issued.token()));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_admin_audit")
                            .toString()
                            .contains(issued.token()));
            var gate = new CountDownLatch(1);
            var jobs = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++)
                jobs.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        invites.accept(
                                                issued.token(), UserLoginsTest.CHANGED, "visitor");
                                        return true;
                                    } catch (UserLogins.Rejected ex) {
                                        assertEquals("invitation_invalid", ex.code);
                                        return false;
                                    }
                                }));
            gate.countDown();
            int winners = 0;
            for (var job : jobs) if (job.get(15, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertTrue(s.logins.account("team", issued.account().userId()).hasPassword());
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='account_invitation_accepted'",
                            Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_account WHERE invitation_hash IS NOT"
                                    + " NULL",
                            Integer.class));
            var login = s.logins.password("team", "alice", UserLoginsTest.CHANGED, "visitor", null);
            assertNotNull(s.identity(login));
            assertFalse((Boolean) login.body().get("passwordChangeRequired"));
            assertThrows(
                    UserLogins.Rejected.class, () -> invites.inspect(issued.token(), "visitor"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void reissueExpiryAccountMemberAndRoleChangesInvalidateOldInvitations(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserLoginsTest.Setup(f);
            var invites = service(f, s);
            var issued = invites.create("team", DRAFT, "platform");
            String user = issued.account().userId();
            var next =
                    invites.reissue("team", user, issued.account().revision(), "platform", null, 0);
            assertThrows(
                    UserLogins.Rejected.class, () -> invites.inspect(issued.token(), "visitor"));
            f.db.update("UPDATE agent_user_account SET invitation_expires=1 WHERE user_id=?", user);
            String expiredCode = next.token();
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(expiredCode, UserLoginsTest.CHANGED, "visitor"));
            next = invites.reissue("team", user, next.account().revision(), "platform", null, 0);
            String code = next.token();
            var member = s.organization.org.member("team", user);
            s.organization.org.updateMember(
                    "team",
                    new OrganizationAccess.Member(
                            user, member.revision(), "Changed", true, member.roleIds(), 0),
                    "platform");
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(code, UserLoginsTest.CHANGED, "visitor"));
            next = invites.reissue("team", user, next.account().revision(), "platform", null, 0);
            String roleCode = next.token();
            var role = s.organization.org.role("team", "member");
            s.organization.org.updateRole(
                    "team",
                    new OrganizationAccess.Role(
                            role.id(),
                            role.revision(),
                            "Changed role",
                            true,
                            role.permissions(),
                            role.allowedAgents(),
                            0),
                    "platform");
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(roleCode, UserLoginsTest.CHANGED, "visitor"));
            next = invites.reissue("team", user, next.account().revision(), "platform", null, 0);
            invites.revoke("team", user, next.account().revision(), "platform");
            String revoked = next.token();
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> invites.accept(revoked, UserLoginsTest.CHANGED, "visitor"));
            assertFalse(s.logins.account("team", user).hasPassword());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void auditFailureRollsBackAcceptanceAndSsoOnlyAccountsCannotBeConverted(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserLoginsTest.Setup(f);
            var invites = service(f, s);
            var ordinary = s.create("ordinary", false);
            assertThrows(
                    UserLogins.Rejected.class,
                    () ->
                            invites.reissue(
                                    "team",
                                    ordinary.userId(),
                                    ordinary.revision(),
                                    "platform",
                                    null,
                                    0));
            var sso =
                    s.logins.create(
                            "team",
                            new UserLogins.Created("sso", "SSO", null, false, Set.of("member")),
                            "platform");
            assertThrows(
                    UserLogins.Rejected.class,
                    () ->
                            invites.reissue(
                                    "team", sso.userId(), sso.revision(), "platform", null, 0));
            var issued = invites.create("team", DRAFT, "platform");
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () -> invites.accept(issued.token(), UserLoginsTest.CHANGED, "visitor"));
            assertFalse(s.logins.account("team", issued.account().userId()).hasPassword());
            assertTrue(invites.info("team", issued.account().userId()).pending());
        }
    }
}
