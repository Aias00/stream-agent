package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class TenantNamespacesTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final List<String> RESERVED =
            List.of("api:alpha", "API:ALPHA", "api-control:catalog", "Api-Control:catalog");

    @ParameterizedTest
    @MethodSource("databases")
    void externalJwtAndPersistedNativeSessionsCannotUseInternalNamespaces(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var json = new ObjectMapper();
            var security =
                    new SessionSecurity(
                            f.db,
                            json,
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            for (String tenant : RESERVED) {
                String bearer =
                        SessionSecurityTest.token(
                                tenant,
                                "alice",
                                "runs:read runs:execute",
                                "test-issuer",
                                "test-app",
                                System.currentTimeMillis() + 60000);
                assertThrows(DurableStore.ProtocolException.class, () -> security.verify(bearer));
                var old =
                        new SessionSecurity.Identity(
                                tenant,
                                "alice",
                                Set.of("runs:read", "runs:execute"),
                                Map.of(),
                                System.currentTimeMillis() + 60000);
                var credentials = f.store.create(UUID.randomUUID().toString());
                f.db.update(
                        "UPDATE agent_session SET"
                            + " tenant_id=?,user_id=?,identity_json=?,identity_expires_at=? WHERE"
                            + " session_id=?",
                        tenant,
                        old.user(),
                        json.writeValueAsString(old),
                        old.expiresAt(),
                        credentials.session_id());
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> security.identity(credentials.session_id()));
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> security.bind(credentials.session_id(), old));
                assertEquals(
                        json.writeValueAsString(old),
                        f.db.queryForObject(
                                "SELECT identity_json FROM agent_session WHERE session_id=?",
                                String.class,
                                credentials.session_id()));
            }
            assertEquals(
                    "api-team",
                    security.verify(
                                    SessionSecurityTest.token(
                                            "api-team",
                                            "alice",
                                            "runs:read",
                                            "test-issuer",
                                            "test-app",
                                            System.currentTimeMillis() + 60000))
                            .tenant());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void nativeProvisioningAndLegacyLoginSessionsRejectReservedTenantsWithoutDeletingData(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var setup = new UserLoginsTest.Setup(f);
            var account = setup.create("alice", false);
            var ordinary = setup.login("alice");
            for (String tenant : RESERVED) {
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                setup.organization.org.update(
                                        new OrganizationAccess.Organization(
                                                tenant, 0, "reserved", true, true, 0),
                                        "admin"));
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                setup.logins.create(
                                        tenant,
                                        new UserLogins.Created(
                                                "bob", "Bob", null, false, Set.of("member")),
                                        "admin"));
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                setup.organization.base.policy.update(
                                        tenant, "alice", Set.of("runs:read"), 0, "admin"));
                assertEquals(
                        401,
                        assertThrows(
                                        UserLogins.Rejected.class,
                                        () ->
                                                setup.logins.password(
                                                        tenant,
                                                        "alice",
                                                        UserLoginsTest.PASSWORD,
                                                        "test",
                                                        null))
                                .status);
                assertEquals(
                        401,
                        assertThrows(
                                        UserLogins.Rejected.class,
                                        () ->
                                                ReflectionTestUtils.invokeMethod(
                                                        setup.logins,
                                                        "oidcStartThrottle",
                                                        tenant,
                                                        "test"))
                                .status);
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tenant_policy WHERE tenant_id=?",
                                Integer.class,
                                tenant));
            }
            String tenant = "api:legacy";
            f.db.update(
                    "INSERT INTO"
                        + " agent_organization(tenant_id,revision,name,managed,enabled,updated_at)"
                        + " VALUES(?,1,'Legacy',1,1,0)",
                    tenant);
            f.db.update(
                    "INSERT INTO"
                        + " agent_org_member(tenant_id,user_id,revision,display_name,enabled,updated_at)"
                        + " VALUES(?,?,1,'Alice',1,0)",
                    tenant,
                    account.userId());
            f.db.update(
                    "INSERT INTO"
                        + " agent_user_account(tenant_id,user_id,login_name,revision,display_name,enabled,password_hash,password_revision,password_change_required,updated_at)"
                        + " SELECT"
                        + " ?,user_id,login_name,revision,display_name,enabled,password_hash,password_revision,password_change_required,updated_at"
                        + " FROM agent_user_account WHERE tenant_id='team' AND user_id=?",
                    tenant,
                    account.userId());
            String login = setup.logins.cookie(ordinary.cookie()).id();
            f.db.update(
                    "UPDATE agent_login_session SET tenant_id=? WHERE session_id=?", tenant, login);
            assertEquals(
                    401,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> setup.logins.cookie(ordinary.cookie()))
                            .status);
            assertThrows(DurableStore.ProtocolException.class, () -> setup.identity(ordinary));
            assertEquals(
                    account.loginName(),
                    setup.logins.account(tenant, account.userId()).loginName());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT revoked FROM agent_login_session WHERE session_id=?",
                            Integer.class,
                            login));
            assertNotNull(setup.identity(setup.login("alice")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void registeringAnApplicationCannotOverwriteAnExistingUnownedPolicy(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var governance =
                    (TenantGovernance) ReflectionTestUtils.getField(f.base.store, "governance");
            var old = new TenantGovernance.Policy(50, 555555, 999999);
            governance.update("api:alpha", old);
            var failure = assertThrows(ApiProblem.class, () -> f.client("alpha"));
            assertEquals(409, failure.status);
            assertEquals("TENANT_NAMESPACE_CONFLICT", failure.code);
            assertEquals(old, governance.policy("api:alpha"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void mixedLegacyTenantsKeepPoliciesAndExistingApiTasksButRejectClientConfigurationWrites(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            for (String id : List.of("organization", "policy", "session")) {
                var client = f.client(id);
                String tenant = ApiAccess.tenant(id);
                var key = f.key(id);
                var principal = f.access.authenticate(key.apiKey(), "tasks:create");
                var task = f.tasks.submit(principal, "before-conflict", f.request());
                var before =
                        f.base.db.queryForMap(
                                "SELECT * FROM agent_tenant_policy WHERE tenant_id=?", tenant);
                if (id.equals("organization"))
                    f.base.db.update(
                            "INSERT INTO"
                                + " agent_organization(tenant_id,revision,name,managed,enabled,updated_at)"
                                + " VALUES(?,1,'Legacy',1,1,0)",
                            tenant);
                else if (id.equals("policy"))
                    f.base.db.update(
                            "INSERT INTO"
                                + " agent_user_policy(tenant_id,user_id,revision,permissions_json,updated_at)"
                                + " VALUES(?,'alice',1,'[]',0)",
                            tenant);
                else {
                    var identity =
                            new SessionSecurity.Identity(
                                    "ordinary-tenant",
                                    "alice",
                                    Set.of("runs:read", "runs:execute"),
                                    Map.of(),
                                    System.currentTimeMillis() + 60000);
                    var nativeSession =
                            f.base.store.create(UUID.randomUUID().toString(), identity, "generate");
                    var legacy =
                            new SessionSecurity.Identity(
                                    tenant,
                                    identity.user(),
                                    identity.permissions(),
                                    identity.profile(),
                                    identity.expiresAt());
                    f.base.db.update(
                            "UPDATE agent_session SET tenant_id=?,identity_json=? WHERE"
                                    + " session_id=?",
                            tenant,
                            ApiPlatformTest.JSON.writeValueAsString(legacy),
                            nativeSession.session_id());
                }
                var failure =
                        assertThrows(
                                ApiProblem.class,
                                () ->
                                        f.access.save(
                                                new ApiAccess.Client(
                                                        id,
                                                        "updated",
                                                        client.environment(),
                                                        true,
                                                        client.revision(),
                                                        client.grants(),
                                                        client.scopes(),
                                                        2,
                                                        1,
                                                        1000,
                                                        123456,
                                                        120),
                                                "admin"));
                assertEquals(409, failure.status);
                assertEquals("TENANT_NAMESPACE_CONFLICT", failure.code);
                assertEquals(
                        before,
                        f.base.db.queryForMap(
                                "SELECT * FROM agent_tenant_policy WHERE tenant_id=?", tenant));
                assertEquals(client, f.access.client(id));
                String run =
                        f.base.db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                task.get("id"));
                var claimed = f.base.store.claim(run, "worker", 60000);
                assertNotNull(claimed);
                f.base.store.complete(claimed, "{\"answer\":\"preserved\"}");
                assertEquals(
                        "COMPLETED",
                        f.tasks
                                .view(
                                        f.access.authenticate(key.apiKey(), "tasks:read"),
                                        (String) task.get("id"))
                                .get("status"));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedRegistrationRollsBackItsPolicyAndConcurrentRegistrationsHaveOneOwner(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var invalid =
                    new ApiAccess.Client(
                            "alpha",
                            "alpha",
                            "test",
                            true,
                            0,
                            Set.of("missing@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.access.save(invalid, "admin")).status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_policy WHERE tenant_id='api:alpha'",
                            Integer.class));
            var start = new CountDownLatch(1);
            var jobs = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 4; i++)
                jobs.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    try {
                                        f.client("alpha");
                                        return true;
                                    } catch (ApiProblem conflict) {
                                        assertEquals(409, conflict.status);
                                        return false;
                                    }
                                }));
            start.countDown();
            int winners = 0;
            for (var job : jobs) if (job.get(15, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client", Integer.class));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_policy WHERE tenant_id='api:alpha'",
                            Integer.class));
            assertNotNull(f.access.authenticate(f.key("alpha").apiKey(), "tasks:create"));
        }
    }
}
