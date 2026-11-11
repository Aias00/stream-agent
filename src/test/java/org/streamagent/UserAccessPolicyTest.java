package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.security.UserAccessPolicy;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class UserAccessPolicyTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final Set<String> FULL =
            Set.of("runs:read", "runs:execute", "tool:math_calculate", "knowledge:read");

    static final class Setup {
        final DurableStoreTest.Fixture f;
        final ObjectMapper json = new ObjectMapper();
        final TransactionTemplate tx;
        final TenantGovernance governance;
        final SessionSecurity security;
        final AdminAudit audit;
        final UserAccessPolicy policy;

        Setup(DurableStoreTest.Fixture f) {
            this.f = f;
            tx = new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            governance = new TenantGovernance(f.db, tx, true, 100, 100000, 200000);
            ReflectionTestUtils.setField(governance, "store", f.store);
            security =
                    new SessionSecurity(
                            f.db,
                            json,
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            audit = new AdminAudit(f.db, json);
            policy = new UserAccessPolicy(f.db, tx, json, governance, f.store, audit);
            use(policy);
            ReflectionTestUtils.setField(f.store, "security", security);
            ReflectionTestUtils.setField(f.store, "governance", governance);
        }

        void use(UserAccessPolicy value) {
            var beans = new StaticListableBeanFactory();
            beans.addBean("userAccessPolicy", value);
            ReflectionTestUtils.setField(
                    security, "userPolicies", beans.getBeanProvider(UserAccessPolicy.class));
        }

        SessionSecurity.Identity identity(String tenant, String user) {
            return new SessionSecurity.Identity(
                    tenant,
                    user,
                    FULL,
                    Map.of("display_name", user),
                    System.currentTimeMillis() + 120000);
        }

        DurableStore.Credentials create(String tenant, String user) {
            return f.store.create(UUID.randomUUID().toString(), identity(tenant, user));
        }

        DurableStore.Binding attach(DurableStore.Credentials c) {
            return f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void intersectsVerifiedScopesWithoutPermanentlyTruncatingTheIdentity(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            String jwt =
                    SessionSecurityTest.token(
                            "tenant-a",
                            "alice",
                            String.join(" ", FULL),
                            "test-issuer",
                            "test-app",
                            System.currentTimeMillis() + 120000);
            var verified = s.security.verify(jwt);
            var c = f.store.create("raw_jwt", verified);
            assertEquals(0, s.policy.get("tenant-a", "alice").revision());
            assertNull(s.policy.get("tenant-a", "alice").permissions());
            assertEquals(FULL, s.security.identity(c.session_id()).permissions());
            var cap = Set.of("runs:read", "tool:math_calculate", "tool:memory_put");
            assertEquals(1, s.policy.update("tenant-a", "alice", cap, 0, "admin").revision());
            assertEquals(
                    Set.of("runs:read", "tool:math_calculate"),
                    s.security.identity(c.session_id()).permissions());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.security.require(c.session_id(), "runs:execute"));
            assertFalse(s.security.allowsTool(c.session_id(), "memory_put", true));
            assertTrue(s.security.allowsTool(c.session_id(), "math_calculate", false));
            var stored =
                    s.json.readValue(
                            f.db.queryForObject(
                                    "SELECT identity_json FROM agent_session WHERE session_id=?",
                                    String.class,
                                    c.session_id()),
                            SessionSecurity.Identity.class);
            assertEquals(FULL, stored.permissions());

            // Replaying the same signed identity can neither refresh nor create a bypass.
            f.store.refreshIdentity(
                    c.session_id(), c.resume_token(), c.client_stream_id(), s.security.verify(jwt));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.security.require(c.session_id(), "runs:execute"));
            var fresh = f.store.create("same_jwt_new_session", s.security.verify(jwt));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.accept(s.attach(fresh), DurableStoreTest.command(1, "denied")));
            assertEquals(2, s.policy.update("tenant-a", "alice", FULL, 1, "admin").revision());
            assertEquals(FULL, s.security.identity(c.session_id()).permissions());
            assertNotNull(
                    f.store.accept(
                            s.attach(c),
                            DurableStoreTest.command(1, "allowed after raising the ceiling")));
            assertFalse(
                    s.security.identity(c.session_id()).permissions().contains("tool:memory_put"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void revocationFencesOutputAndUncertainToolsButKeepsResumeAndFinishedSteps(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var a = s.create("tenant-a", "alice");
            var second = s.create("tenant-a", "alice");
            var bob = s.create("tenant-a", "bob");
            var binding = s.attach(a);
            var secondBinding = s.attach(second);
            var bobBinding = s.attach(bob);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "work before revocation"))
                                    .runId(),
                            "worker",
                            60000);
            var otherRun =
                    f.store.accept(
                            secondBinding, DurableStoreTest.command(1, "queued before revocation"));
            f.store.step(run, "RAG", "COMPLETED");
            f.store.step(run, "MEMORY", "FAILED");
            f.store.step(run, "LLM", "RUNNING");
            f.db.update(
                    "UPDATE agent_step SET started_at=17,updated_at=23,finished_at=23 WHERE"
                            + " run_id=? AND step_key IN ('RAG','MEMORY')",
                    run.id());
            var finished =
                    f.db.queryForList(
                            "SELECT * FROM agent_step WHERE run_id=? AND step_key IN"
                                    + " ('RAG','MEMORY') ORDER BY step_key",
                            run.id());
            var ledger = new ToolLedger(f.db, f.store);
            var done =
                    ledger.start(run, 1, "finished_tool", "math_calculate", "{}", "schema", false);
            ledger.finish(run, done.id(), "COMPLETED", "{}", "");
            var pending = ledger.start(run, 2, "pending_tool", "memory_put", "{}", "schema", true);
            assertTrue(
                    f.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("before")
                                    .build()));
            s.policy.update(
                    "tenant-a", "alice", Set.of("runs:read", "runs:execute"), 0, "operator");

            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertEquals("CANCELLED", f.store.run(otherRun.runId()).status());
            assertFalse(f.store.owns(binding));
            assertFalse(f.store.owns(secondBinding));
            assertTrue(f.store.owns(bobBinding));
            assertFalse(f.store.active(run));
            assertFalse(f.store.renew(run, 60000));
            assertFalse(
                    f.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("forbidden after revocation")
                                    .build()));
            assertEquals(
                    finished,
                    f.db.queryForList(
                            "SELECT * FROM agent_step WHERE run_id=? AND step_key IN"
                                    + " ('RAG','MEMORY') ORDER BY step_key",
                            run.id()));
            assertEquals(
                    "CANCELLED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_step WHERE run_id=? AND step_key='LLM'",
                            String.class,
                            run.id()));
            assertEquals(
                    "COMPLETED", ledger.calls(a.session_id(), run.id()).getFirst().get("status"));
            assertEquals("UNKNOWN", ledger.calls(a.session_id(), run.id()).get(1).get("status"));
            assertThrows(
                    CancellationException.class,
                    () -> ledger.finish(run, pending.id(), "COMPLETED", "{}", ""));
            assertTrue(
                    f.store.events(a.session_id(), 0, 100).stream()
                            .anyMatch(
                                    e ->
                                            e.getType().equals("generation.cancelled")
                                                    && e.getText().equals("permissions_changed")));
            assertTrue(
                    f.store.events(a.session_id(), 0, 100).stream()
                            .noneMatch(e -> e.getText().contains("forbidden after revocation")));
            assertFalse(
                    f.db.queryForObject(
                                    "SELECT token_hash FROM agent_session WHERE session_id=?",
                                    String.class,
                                    a.session_id())
                            .isEmpty());
            assertEquals(
                    3,
                    f.store
                            .accept(
                                    s.attach(a),
                                    DurableStoreTest.command(2, "same session can continue"))
                            .expected());
            assertFalse(s.security.allowsTool(a.session_id(), "math_calculate", false));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void validatesScopesAndUsesRevisionChecksWithoutCancellingUnchangedGrants(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            var c = s.create("tenant-a", "alice");
            var binding = s.attach(c);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "stable grants"))
                                    .runId(),
                            "worker",
                            60000);
            var cap = new HashSet<>(FULL);
            cap.add("extra:scope");
            s.policy.update("tenant-a", "alice", cap, 0, "admin");
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(binding));
            for (String bad :
                    List.of("*", "tool:*", "scope with spaces", "scope\ncontrol", "x".repeat(101)))
                assertThrows(
                        IllegalArgumentException.class,
                        () -> s.policy.update("tenant-a", "alice", Set.of(bad), 1, "admin"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.policy.update("tenant-a", "alice", null, 1, "admin"));
            var tooMany = new HashSet<String>();
            for (int i = 0; i < 129; i++) tooMany.add("scope:" + i);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.policy.update("tenant-a", "alice", tooMany, 1, "admin"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.policy.update("tenant-a", "alice", Set.of(), -1, "admin"));
            assertThrows(
                    UserAccessPolicy.Conflict.class,
                    () -> s.policy.update("tenant-a", "alice", Set.of(), 0, "admin"));
            var gate = new CountDownLatch(1);
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++)
                results.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        s.policy.update("tenant-a", "alice", FULL, 1, "admin");
                                        return true;
                                    } catch (UserAccessPolicy.Conflict ex) {
                                        return false;
                                    }
                                }));
            gate.countDown();
            int winners = 0;
            for (var result : results) if (result.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertEquals(2, s.policy.get("tenant-a", "alice").revision());
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(binding));
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='user_permissions_updated'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void policyAuditAndRevocationRollBackTogether(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var c = s.create("tenant-a", "alice");
            var binding = s.attach(c);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "atomic policy"))
                                    .runId(),
                            "worker",
                            60000);
            var brokenAudit = mock(AdminAudit.class);
            doThrow(new IllegalStateException("audit unavailable"))
                    .when(brokenAudit)
                    .record(anyString(), anyString(), anyString(), anyString(), anyMap());
            var brokenPolicy =
                    new UserAccessPolicy(f.db, s.tx, s.json, s.governance, f.store, brokenAudit);
            s.use(brokenPolicy);
            long high = f.store.highWater(c.session_id());
            assertThrows(
                    IllegalStateException.class,
                    () -> brokenPolicy.update("tenant-a", "alice", Set.of(), 0, "admin"));
            assertEquals(0, s.policy.get("tenant-a", "alice").revision());
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(binding));
            assertEquals(high, f.store.highWater(c.session_id()));
            assertEquals(FULL, s.security.identity(c.session_id()).permissions());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='user_permissions_updated'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tenantAndUserCaseKeepCapsIsolated(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var upper = s.create("Tenant-A", "Alice");
            var lowerUser = s.create("Tenant-A", "alice");
            var lowerTenant = s.create("tenant-a", "Alice");
            s.policy.update("Tenant-A", "Alice", Set.of("runs:read"), 0, "admin");
            assertEquals(
                    Set.of("runs:read"), s.security.identity(upper.session_id()).permissions());
            assertEquals(FULL, s.security.identity(lowerUser.session_id()).permissions());
            assertEquals(FULL, s.security.identity(lowerTenant.session_id()).permissions());
            s.policy.update("Tenant-A", "alice", Set.of(), 0, "admin");
            s.policy.update("tenant-a", "Alice", Set.of("runs:execute"), 0, "admin");
            assertEquals(
                    3,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_user_policy", Integer.class));
            assertEquals(Set.of("runs:read"), s.policy.get("Tenant-A", "Alice").permissions());
            assertTrue(s.security.identity(lowerUser.session_id()).permissions().isEmpty());
            assertEquals(
                    Set.of("runs:execute"),
                    s.security.identity(lowerTenant.session_id()).permissions());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void corruptStoredPoliciesFailClosedAndEmptyCapsDoNotInherit(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var c = s.create("tenant-a", "alice");
            assertThrows(IllegalArgumentException.class, () -> s.policy.get("../tenant", "alice"));
            assertThrows(IllegalArgumentException.class, () -> s.policy.get("tenant-a", ""));
            s.policy.update("tenant-a", "alice", Set.of(), 0, "admin");
            assertTrue(s.security.identity(c.session_id()).permissions().isEmpty());
            for (String invalid : List.of("null", "[\"tool:*\"]", "[null]", "{invalid")) {
                f.db.update(
                        "UPDATE agent_user_policy SET permissions_json=? WHERE tenant_id='tenant-a'"
                                + " AND user_id='alice'",
                        invalid);
                assertThrows(
                        IllegalStateException.class,
                        () -> s.security.require(c.session_id(), "runs:execute"));
            }
            f.db.update(
                    "UPDATE agent_user_policy SET permissions_json='[]' WHERE tenant_id='tenant-a'"
                            + " AND user_id='alice'");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.security.require(c.session_id(), "runs:execute"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void admissionAndPolicyLoweringSerializeWithoutARevocationBypass(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new Setup(f);
            for (int attempt = 0; attempt < 6; attempt++) {
                String user = "race-" + attempt;
                var c = s.create("race-tenant", user);
                var binding = s.attach(c);
                var gate = new CountDownLatch(1);
                var admission =
                        threads.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return f.store.accept(
                                                binding,
                                                DurableStoreTest.command(1, "race admission"));
                                    } catch (DurableStore.ProtocolException ex) {
                                        assertTrue(
                                                Set.of("unauthorized", "stale_connection")
                                                        .contains(ex.code));
                                        return null;
                                    }
                                });
                var revoke =
                        threads.submit(
                                () -> {
                                    gate.await();
                                    return s.policy.update(
                                            "race-tenant", user, Set.of("runs:read"), 0, "admin");
                                });
                gate.countDown();
                admission.get(10, TimeUnit.SECONDS);
                assertEquals(1, revoke.get(10, TimeUnit.SECONDS).revision());
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run WHERE session_id=? AND status IN"
                                        + " ('CREATED','RUNNING')",
                                Integer.class,
                                c.session_id()));
                // The original, still-valid JWT identity cannot put removed grants back.
                f.store.refreshIdentity(
                        c.session_id(),
                        c.resume_token(),
                        c.client_stream_id(),
                        s.identity("race-tenant", user));
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () ->
                                f.store.accept(
                                        s.attach(c),
                                        DurableStoreTest.command(2, "old identity replay")));
                assertEquals(
                        Set.of("runs:read"), s.security.identity(c.session_id()).permissions());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void agentAccessNarrowingFencesOnlyAffectedSessionsAndReauthorizationRestoresResume(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new Setup(f);
            var general = s.create("tenant-a", "alice");
            var research = s.create("tenant-a", "alice");
            var bob = s.create("tenant-a", "bob");
            f.db.update(
                    "UPDATE agent_session SET agent_id='research' WHERE session_id=?",
                    research.session_id());
            var identity = s.identity("tenant-a", "alice");
            assertTrue(s.security.allowsAgent(identity, "research"));
            s.policy.update("tenant-a", "alice", FULL, Set.of("default", "research"), 0, "admin");
            var generalBinding = s.attach(general);
            var researchBinding = s.attach(research);
            var bobBinding = s.attach(bob);
            var generalRun =
                    f.store.claim(
                            f.store
                                    .accept(
                                            generalBinding,
                                            DurableStoreTest.command(1, "general work"))
                                    .runId(),
                            "worker",
                            60000);
            var researchRun =
                    f.store.claim(
                            f.store
                                    .accept(
                                            researchBinding,
                                            DurableStoreTest.command(1, "research work"))
                                    .runId(),
                            "worker",
                            60000);
            var narrowed =
                    s.policy.update("tenant-a", "alice", FULL, Set.of("default"), 1, "admin");
            assertEquals(Set.of("default"), narrowed.allowedAgents());
            assertTrue(f.store.active(generalRun));
            assertTrue(f.store.owns(generalBinding));
            assertEquals("CANCELLED", f.store.run(researchRun.id()).status());
            assertFalse(f.store.owns(researchBinding));
            assertTrue(f.store.owns(bobBinding));
            assertFalse(
                    f.store.output(
                            researchRun,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("denied agent output")
                                    .build()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.security.identity(research.session_id()));
            assertThrows(DurableStore.ProtocolException.class, () -> s.attach(research));
            assertFalse(s.security.allowsAgent(identity, "research"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.security.requireAgent(identity, "research"));
            s.security.requireAgent(identity, "default");
            // Existing scope-only callers preserve the current agent restriction.
            assertEquals(
                    Set.of("default"),
                    s.policy.update("tenant-a", "alice", FULL, 2, "admin").allowedAgents());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            f.store.refreshIdentity(
                                    research.session_id(),
                                    research.resume_token(),
                                    research.client_stream_id(),
                                    identity));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> s.security.identity(research.session_id()));
            // Explicit null lifts the agent ceiling, allowing the original capability to resume.
            assertNull(
                    s.policy.update("tenant-a", "alice", FULL, null, 3, "admin").allowedAgents());
            assertEquals(FULL, s.security.identity(research.session_id()).permissions());
            assertTrue(s.security.allowsAgent(identity, "research"));
            var resumed = s.attach(research);
            assertEquals(
                    3,
                    f.store
                            .accept(resumed, DurableStoreTest.command(2, "research reauthorized"))
                            .expected());
            assertEquals(
                    Set.of(),
                    s.policy
                            .update("tenant-a", "alice", FULL, Set.of(), 4, "admin")
                            .allowedAgents());
            assertFalse(s.security.allowsAgent(identity, "default"));
            assertFalse(s.security.allowsAgent(identity, "research"));
            for (String invalid : List.of("*", "bad/id", "agent.with.dot", "x".repeat(65)))
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                s.policy.update(
                                        "tenant-a", "alice", FULL, Set.of(invalid), 5, "admin"));
            var tooMany = new HashSet<String>();
            for (int i = 0; i < 65; i++) tooMany.add("agent-" + i);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.policy.update("tenant-a", "alice", FULL, tooMany, 5, "admin"));
        }
    }
}
