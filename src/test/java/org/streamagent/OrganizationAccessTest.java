package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.admin.AdminDirectory;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class OrganizationAccessTest {
    @ParameterizedTest
    @MethodSource("databases")
    void concurrentMemberChangesHaveOneWinnerAndFenceTheOldWriterOnce(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            s.organization("team", true);
            s.role("team", "writer", FULL, Set.of("default"));
            s.role("team", "reader", Set.of("runs:read"), Set.of("default"));
            s.role("team", "denied", Set.of(), Set.of("default"));
            var member = s.member("team", "alice", "writer");
            var credentials = s.base.create("team", "alice");
            var binding = s.base.attach(credentials);
            var run = s.run(binding);
            long epoch =
                    f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            credentials.session_id());
            long audits =
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='team' AND"
                                    + " action_name='organization_member_updated'",
                            Long.class);
            var second =
                    new OrganizationAccess(
                            f.db, s.base.json, s.base.governance, f.store, s.base.audit);
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<OrganizationAccess.Member>>();
            for (String role : List.of("reader", "denied")) {
                var node = role.equals("reader") ? s.org : second;
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return node.updateMember(
                                                "team",
                                                new OrganizationAccess.Member(
                                                        "alice",
                                                        member.revision(),
                                                        role,
                                                        true,
                                                        Set.of(role),
                                                        0),
                                                "competing-admin");
                                    } catch (OrganizationAccess.Conflict ex) {
                                        return null;
                                    }
                                }));
            }
            gate.countDown();
            var winners = new ArrayList<OrganizationAccess.Member>();
            for (var attempt : attempts) {
                var result = attempt.get(15, TimeUnit.SECONDS);
                if (result != null) winners.add(result);
            }
            assertEquals(1, winners.size());
            assertEquals(member.revision() + 1, winners.getFirst().revision());
            assertEquals(winners.getFirst(), s.org.member("team", "alice"));
            assertEquals(
                    1,
                    winners.getFirst().roleIds().size(),
                    "conflicting role assignments must never be merged");
            assertFalse(f.store.owns(binding));
            assertFalse(f.store.active(run));
            assertEquals(
                    epoch + 1,
                    f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            credentials.session_id()));
            assertEquals(
                    audits + 1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='team' AND"
                                    + " action_name='organization_member_updated'",
                            Long.class));
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final Set<String> FULL = UserAccessPolicyTest.FULL;

    @Test
    void anonymousDeploymentCannotMutateOrganizationStateThroughTheService() {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var governance = org.mockito.Mockito.mock(TenantGovernance.class);
        var store = org.mockito.Mockito.mock(DurableStore.class);
        var audit = org.mockito.Mockito.mock(org.streamagent.domain.admin.AdminAudit.class);
        var service =
                new OrganizationAccess(
                        db,
                        new com.fasterxml.jackson.databind.ObjectMapper(),
                        governance,
                        store,
                        audit);
        assertThrows(
                IllegalStateException.class,
                () ->
                        service.update(
                                new OrganizationAccess.Organization(
                                        "team", 0, "Team", true, true, 0),
                                "admin"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        service.updateRole(
                                "team",
                                new OrganizationAccess.Role(
                                        "reader", 0, "Reader", true, Set.of(), Set.of(), 0),
                                "admin"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        service.updateMember(
                                "team",
                                new OrganizationAccess.Member(
                                        "alice", 0, "Alice", true, Set.of(), 0),
                                "admin"));
        org.mockito.Mockito.verifyNoInteractions(db, store, audit);
    }

    static final class Setup {
        final UserAccessPolicyTest.Setup base;
        final OrganizationAccess org;

        Setup(DurableStoreTest.Fixture fixture) {
            base = new UserAccessPolicyTest.Setup(fixture);
            org =
                    new OrganizationAccess(
                            fixture.db, base.json, base.governance, fixture.store, base.audit);
            var beans = new StaticListableBeanFactory();
            beans.addBean("organization", org);
            ReflectionTestUtils.setField(
                    base.security,
                    "organizations",
                    beans.getBeanProvider(OrganizationAccess.class));
        }

        OrganizationAccess.Organization organization(String tenant, boolean managed) {
            return org.update(
                    new OrganizationAccess.Organization(tenant, 0, tenant, managed, true, 0),
                    "test-admin");
        }

        OrganizationAccess.Role role(
                String tenant, String id, Set<String> scopes, Set<String> agents) {
            return org.updateRole(
                    tenant,
                    new OrganizationAccess.Role(id, 0, id, true, scopes, agents, 0),
                    "test-admin");
        }

        OrganizationAccess.Member member(String tenant, String user, String... roles) {
            return org.updateMember(
                    tenant,
                    new OrganizationAccess.Member(user, 0, user, true, Set.of(roles), 0),
                    "test-admin");
        }

        DurableStore.Run run(DurableStore.Binding binding) {
            return base.f.store.claim(
                    base.f
                            .store
                            .accept(binding, DurableStoreTest.command(1, "organization task"))
                            .runId(),
                    "worker",
                    30000);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void stagingPreservesLegacyAccessAndActivationAppliesRolesWithoutOverwritingJwt(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var c = s.base.create("team", "alice");
            var binding = s.base.attach(c);
            var run = s.run(binding);
            var organization = s.organization("team", false);
            s.role("team", "reader", Set.of("runs:read"), Set.of("default"));
            s.member("team", "alice", "reader");
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(binding));
            assertEquals(FULL, s.base.security.identity(c.session_id()).permissions());
            s.org.update(
                    new OrganizationAccess.Organization(
                            "team", organization.revision(), "Team", true, true, 0),
                    "test-admin");
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertFalse(f.store.owns(binding));
            assertEquals(
                    Set.of("runs:read"), s.base.security.identity(c.session_id()).permissions());
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT identity_json FROM agent_session WHERE session_id=?",
                                    String.class,
                                    c.session_id())
                            .contains("runs:execute"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.base.security.require(c.session_id(), "runs:execute"));
            assertThrows(
                    DurableStore.ProtocolException.class, () -> s.base.create("team", "outsider"));
            assertNotNull(s.base.create("unmanaged-other-tenant", "outsider"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void roleUnionIntersectsJwtAndUserCeilingsAndAgentAccessIsNotSharedAcrossTenants(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.organization("team", true);
            s.role("team", "reader", Set.of("runs:read", "memory:write"), Set.of("default"));
            s.role(
                    "team",
                    "tools",
                    Set.of("tool:math_calculate", "knowledge:read"),
                    Set.of("research"));
            s.member("team", "alice", "reader", "tools");
            var c = s.base.create("team", "alice");
            assertEquals(
                    Set.of("runs:read", "tool:math_calculate", "knowledge:read"),
                    s.base.security.identity(c.session_id()).permissions());
            assertTrue(s.base.security.allowsAgent(s.base.identity("team", "alice"), "research"));
            s.base.policy.update(
                    "team",
                    "alice",
                    Set.of("runs:read", "runs:execute", "memory:write"),
                    Set.of("default"),
                    0,
                    "test-admin");
            assertEquals(
                    Set.of("runs:read"), s.base.security.identity(c.session_id()).permissions());
            assertFalse(s.base.security.allowsAgent(s.base.identity("team", "alice"), "research"));
            s.organization("other", true);
            s.role("other", "unrelated", FULL, null);
            assertThrows(
                    OrganizationAccess.Missing.class, () -> s.member("other", "alice", "reader"));
            assertThrows(
                    DurableStore.ProtocolException.class, () -> s.base.create("other", "alice"));
            assertEquals(0, s.org.member("other", "alice").revision());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void roleChangeOnAnotherNodeCancelsOnlyAffectedWorkAndPreservesUncertainToolsAndFinishedAudit(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.organization("team", true);
            var writer = s.role("team", "writer", FULL, null);
            s.role("team", "other", FULL, null);
            s.member("team", "alice", "writer");
            s.member("team", "bob", "other");
            var ca = s.base.create("team", "alice");
            var ba = s.base.attach(ca);
            var a = s.run(ba);
            var cb = s.base.create("team", "bob");
            var bb = s.base.attach(cb);
            var b = s.run(bb);
            var ledger = new ToolLedger(f.db, f.store);
            ledger.start(a, 1, "pending_write", "memory_put", "{}", "schema", true);
            f.store.step(a, "RAG", "COMPLETED");
            f.store.step(a, "LLM", "RUNNING");
            var finished =
                    f.db.queryForMap(
                            "SELECT * FROM agent_step WHERE run_id=? AND step_key='RAG'", a.id());
            var secondNode =
                    new OrganizationAccess(
                            f.db, s.base.json, s.base.governance, f.store, s.base.audit);
            secondNode.updateRole(
                    "team",
                    new OrganizationAccess.Role(
                            writer.id(), writer.revision(), "Writer paused", false, FULL, null, 0),
                    "second-node-admin");
            assertEquals("CANCELLED", f.store.run(a.id()).status());
            assertFalse(f.store.owns(ba));
            assertTrue(f.store.active(b));
            assertTrue(f.store.owns(bb));
            assertEquals("UNKNOWN", ledger.calls(ca.session_id(), a.id()).getFirst().get("status"));
            assertEquals(
                    finished,
                    f.db.queryForMap(
                            "SELECT * FROM agent_step WHERE run_id=? AND step_key='RAG'", a.id()));
            assertEquals(
                    "CANCELLED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_step WHERE run_id=? AND step_key='LLM'",
                            String.class,
                            a.id()));
            assertFalse(
                    f.store.output(
                            a,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late unauthorized output")
                                    .build()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.base.security.identity(ca.session_id()));
            assertTrue(
                    f.store.events(ca.session_id(), 0, 100).stream()
                            .anyMatch(
                                    e ->
                                            e.getType().equals("generation.cancelled")
                                                    && e.getText().equals("role_changed")));
            var renamed = s.org.role("team", "other");
            s.org.updateRole(
                    "team",
                    new OrganizationAccess.Role(
                            renamed.id(), renamed.revision(), "Renamed only", true, FULL, null, 0),
                    "test-admin");
            assertTrue(f.store.active(b));
            assertTrue(f.store.owns(bb));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void memberAndOrganizationDisableApplyToAllSessionsAndCanBeRestoredWithSameVerifiedIdentity(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var organization = s.organization("team", true);
            s.role("team", "member", FULL, null);
            var member = s.member("team", "alice", "member");
            s.member("team", "bob", "member");
            var first = s.base.create("team", "alice");
            var second = s.base.create("team", "alice");
            var bob = s.base.create("team", "bob");
            var b1 = s.base.attach(first);
            var b2 = s.base.attach(second);
            var bb = s.base.attach(bob);
            var run = s.run(b1);
            var disabled =
                    s.org.updateMember(
                            "team",
                            new OrganizationAccess.Member(
                                    "alice",
                                    member.revision(),
                                    "Alice",
                                    false,
                                    member.roleIds(),
                                    0),
                            "test-admin");
            assertFalse(f.store.owns(b1));
            assertFalse(f.store.owns(b2));
            assertTrue(f.store.owns(bb));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertThrows(
                    DurableStore.ProtocolException.class, () -> s.base.create("team", "alice"));
            s.org.updateMember(
                    "team",
                    new OrganizationAccess.Member(
                            "alice", disabled.revision(), "Alice", true, member.roleIds(), 0),
                    "test-admin");
            assertNotNull(s.base.attach(first));
            s.org.update(
                    new OrganizationAccess.Organization(
                            "team", organization.revision(), "Team", true, false, 0),
                    "test-admin");
            assertFalse(f.store.owns(bb));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.base.security.currentIdentity(jwt("team", "bob")));
        }
    }

    static String jwt(String tenant, String user) {
        try {
            return SessionSecurityTest.token(
                    tenant,
                    user,
                    String.join(" ", FULL),
                    "test-issuer",
                    "test-app",
                    System.currentTimeMillis() + 120000);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void keysAndMemberPaginationAreCaseSensitiveAndDirectoryIncludesProvisionedMembers(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            s.organization("Team", true);
            s.organization("team", true);
            s.role("Team", "Reader", FULL, Set.of("default"));
            s.role("Team", "reader", Set.of("runs:read"), Set.of());
            s.role("team", "Reader", Set.of("runs:read"), Set.of("default"));
            s.member("Team", "Alice", "Reader");
            s.member("Team", "alice", "reader");
            s.member("team", "Alice", "Reader");
            assertEquals(2, s.org.roles("Team").size());
            assertEquals(1, s.org.roles("team").size());
            var page = s.org.members("Team", "", 1);
            assertEquals("Alice", page.get("nextCursor"));
            assertEquals(true, page.get("hasMore"));
            var last = s.org.members("Team", "Alice", 1);
            assertEquals(false, last.get("hasMore"));
            assertEquals(
                    "alice",
                    ((OrganizationAccess.Member) ((List<?>) last.get("items")).getFirst())
                            .userId());
            assertTrue(s.base.security.allowsAgent(s.base.identity("Team", "Alice"), "default"));
            assertFalse(s.base.security.allowsAgent(s.base.identity("Team", "alice"), "default"));
            var directory = new AdminDirectory(f.db, s.base.json, s.base.policy);
            assertEquals(2, ((List<?>) directory.users("Team", 50, 0).get("items")).size());
            assertThrows(IllegalArgumentException.class, () -> s.org.members("Team", "", 101));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentTenantMemberProvisioningAndRoleReplacementAvoidEmptyRangeDeleteDeadlocks(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            int count = 32;
            for (int i = 0; i < count; i++) {
                String tenant = "parallel-" + i;
                s.organization(tenant, true);
                s.role(tenant, "first", FULL, null);
                s.role(tenant, "second", Set.of("runs:read"), Set.of("default"));
            }
            var gate = new CountDownLatch(1);
            var tasks = new ArrayList<Future<OrganizationAccess.Member>>();
            for (int i = 0; i < count; i++) {
                String tenant = "parallel-" + i;
                tasks.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return s.member(tenant, "capacity-user", "first");
                                }));
            }
            gate.countDown();
            for (var task : tasks)
                assertEquals(Set.of("first"), task.get(15, TimeUnit.SECONDS).roleIds());
            tasks.clear();
            for (int i = 0; i < count; i++) {
                String tenant = "parallel-" + i;
                tasks.add(
                        pool.submit(
                                () ->
                                        s.org.updateMember(
                                                tenant,
                                                new OrganizationAccess.Member(
                                                        "capacity-user",
                                                        1,
                                                        "Capacity",
                                                        true,
                                                        Set.of("second"),
                                                        0),
                                                "admin")));
            }
            for (var task : tasks)
                assertEquals(Set.of("second"), task.get(15, TimeUnit.SECONDS).roleIds());
            assertEquals(
                    count,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_org_member_role", Integer.class));
            for (int i = 0; i < count; i++)
                assertEquals(
                        Set.of("second"), s.org.member("parallel-" + i, "capacity-user").roleIds());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentRoleUpdatesHaveOneWinnerAndAuditFailureRollsBackPolicyFencingAndAssignments(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            s.organization("team", true);
            var role = s.role("team", "writer", FULL, null);
            var member = s.member("team", "alice", "writer");
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++)
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        s.org.updateRole(
                                                "team",
                                                new OrganizationAccess.Role(
                                                        role.id(),
                                                        role.revision(),
                                                        "Renamed writer",
                                                        true,
                                                        FULL,
                                                        null,
                                                        0),
                                                "concurrent-admin");
                                        return true;
                                    } catch (OrganizationAccess.Conflict ex) {
                                        return false;
                                    }
                                }));
            gate.countDown();
            int winners = 0;
            for (var attempt : attempts) if (attempt.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            var c = s.base.create("team", "alice");
            var b = s.base.attach(c);
            var run = s.run(b);
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () ->
                            s.org.updateMember(
                                    "team",
                                    new OrganizationAccess.Member(
                                            "alice",
                                            member.revision(),
                                            "Alice disabled",
                                            false,
                                            Set.of(),
                                            0),
                                    "test-admin"));
            assertEquals(member, s.org.member("team", "alice"));
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(b));
            assertEquals(FULL, s.base.security.identity(c.session_id()).permissions());
        }
    }
}
