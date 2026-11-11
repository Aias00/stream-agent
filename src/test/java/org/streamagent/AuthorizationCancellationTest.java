package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.stream.Stream;

/** Revocation must update the same durable views as ordinary cancellation. */
class AuthorizationCancellationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static void cancelled(
            DurableStoreTest.Fixture f, DurableStore.Run before, String reason) {
        assertEquals("CANCELLED", f.store.run(before.id()).status());
        assertEquals(before.epoch() + 1, f.store.run(before.id()).epoch());
        assertFalse(f.store.active(before));
        assertFalse(
                f.store.output(
                        before,
                        ServerEvent.newBuilder().setType("text.delta").setText("late").build()));
        var transitions =
                f.db.queryForList(
                        "SELECT from_status,to_status,reason_code FROM agent_run_transition WHERE"
                                + " run_id=? AND kind='RUN' AND to_status='CANCELLED'",
                        before.id());
        assertEquals(1, transitions.size());
        assertEquals(before.status(), transitions.getFirst().get("from_status"));
        assertEquals(reason, transitions.getFirst().get("reason_code"));
        var attempts =
                f.db.queryForList(
                        "SELECT status,reason_code,finished_at FROM agent_run_attempt WHERE"
                                + " run_id=?",
                        before.id());
        if (before.status().equals("RUNNING")) {
            assertEquals(1, attempts.size());
            assertEquals("CANCELLED", attempts.getFirst().get("status"));
            assertEquals(reason, attempts.getFirst().get("reason_code"));
            assertTrue(((Number) attempts.getFirst().get("finished_at")).longValue() > 0);
        } else assertTrue(attempts.isEmpty());
        assertEquals(
                1,
                f.store.events(before.sessionId(), 0, 100).stream()
                        .filter(
                                event ->
                                        event.getGenerationId().equals(before.id())
                                                && event.getType().equals("generation.cancelled")
                                                && event.getText().equals(reason))
                        .count());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void roleAndUserPolicyRevocationCloseRunningAndQueuedHistory(String backend) {
        for (boolean roleChange : List.of(true, false))
            try (var f = new DurableStoreTest.Fixture(backend)) {
                var s = new OrganizationAccessTest.Setup(f);
                s.organization("team", true);
                var role = s.role("team", "writer", OrganizationAccessTest.FULL, Set.of("default"));
                s.role("team", "other", OrganizationAccessTest.FULL, Set.of("default"));
                s.member("team", "alice", "writer");
                s.member("team", "bob", "other");
                var active = s.run(s.base.attach(s.base.create("team", "alice")));
                var queued =
                        f.store.run(
                                f.store
                                        .accept(
                                                s.base.attach(s.base.create("team", "alice")),
                                                DurableStoreTest.command(1, "queued"))
                                        .runId());
                var unaffected = s.run(s.base.attach(s.base.create("team", "bob")));
                f.store.step(active, "RAG", "COMPLETED");
                f.store.step(active, "LLM", "RUNNING");
                var finished =
                        f.db.queryForMap(
                                "SELECT * FROM agent_step WHERE run_id=? AND step_key='RAG'",
                                active.id());
                var ledger = new ToolLedger(f.db, f.store);
                var call = ledger.start(active, 1, "pending", "memory_put", "{}", "schema", true);
                String reason = roleChange ? "role_changed" : "permissions_changed";
                if (roleChange)
                    s.org.updateRole(
                            "team",
                            new OrganizationAccess.Role(
                                    role.id(),
                                    role.revision(),
                                    role.name(),
                                    true,
                                    Set.of("runs:read"),
                                    Set.of("default"),
                                    0),
                            "admin");
                else s.base.policy.update("team", "alice", Set.of("runs:read"), 0, "admin");
                cancelled(f, active, reason);
                cancelled(f, queued, reason);
                assertTrue(f.store.active(unaffected));
                assertEquals(
                        finished,
                        f.db.queryForMap(
                                "SELECT * FROM agent_step WHERE run_id=? AND step_key='RAG'",
                                active.id()));
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run_transition WHERE run_id=? AND"
                                    + " kind='STEP' AND step_key='LLM' AND to_status='CANCELLED'"
                                    + " AND reason_code=?",
                                Integer.class,
                                active.id(),
                                reason));
                var tool =
                        f.db.queryForMap(
                                "SELECT status,error_code FROM agent_tool_call WHERE call_id=?",
                                call.id());
                assertEquals("UNKNOWN", tool.get("status"));
                assertEquals(reason, tool.get("error_code"));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void logoutClosesAttemptWithoutReauthenticatingRevokedLogin(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserLoginsTest.Setup(f);
            s.create("alice", false);
            var login = s.login("alice");
            var identity = s.identity(login);
            var c = f.store.create("logout_history", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "work"), identity)
                                    .runId(),
                            "worker",
                            30000);
            assertTrue(s.logins.logout(login.cookie(), null, s.csrf(login)));
            cancelled(f, run, "login_revoked");
            assertThrows(DurableStore.ProtocolException.class, () -> s.identity(login));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void apiTenantBlockCommitsTerminalEventRevisionAndAttemptExactlyOnce(String backend)
            throws Exception {
        for (int protocol : List.of(1, 2))
            try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
                var caller = f.caller();
                String capability = protocol == 1 ? "generate.text" : "read.public",
                        version = protocol == 1 ? "1" : "2";
                var activeTask = f.submit(caller, capability, version, protocol);
                var queuedTask = f.submit(caller, capability, version, protocol);
                String activeId = (String) activeTask.get("id"),
                        queuedId = (String) queuedTask.get("id");
                var active =
                        f.base.store.claim(
                                f.base.db.queryForObject(
                                        "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                        String.class,
                                        activeId),
                                "worker",
                                30000);
                var queued =
                        f.base.store.run(
                                f.base.db.queryForObject(
                                        "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                        String.class,
                                        queuedId));
                var before = f.tasks.view(caller, activeId, protocol);
                var governance =
                        (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
                governance.block("api:alpha", "", true, "admin");
                cancelled(f.base, active, "identity_revoked");
                cancelled(f.base, queued, "identity_revoked");
                for (String id : List.of(activeId, queuedId)) {
                    assertEquals("CANCELLED", f.tasks.view(caller, id, protocol).get("status"));
                    assertEquals(
                            1,
                            f.base.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                            + " event_type='task.cancelled'",
                                    Integer.class,
                                    id));
                }
                var after = f.tasks.view(caller, activeId, protocol);
                if (protocol == 2) {
                    assertEquals(
                            ((Number) before.get("revision")).longValue() + 1,
                            ((Number) after.get("revision")).longValue());
                    assertEquals(
                            Long.parseLong((String) before.get("event_sequence")) + 1,
                            Long.parseLong((String) after.get("event_sequence")));
                    assertNotNull(after.get("events_expires_at"));
                }
                governance.block("api:alpha", "", true, "admin");
                assertEquals(after, f.tasks.view(caller, activeId, protocol));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                        + " event_type='task.cancelled'",
                                Integer.class,
                                activeId));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedBlockRollsBackPolicyAndAllCancellationProjections(String backend) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            var caller = f.caller();
            var task = f.submit(caller, "read.public", "2", 2);
            String id = (String) task.get("id");
            var run =
                    f.base.store.claim(
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    id),
                            "worker",
                            30000);
            var before = f.tasks.view(caller, id, 2);
            var history = f.base.store.executionHistory(run.sessionId(), run.id(), 0, 100);
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            f.base.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () -> governance.block("api:alpha", "", true, "admin"));
            assertEquals(before, f.tasks.view(caller, id, 2));
            assertEquals(history, f.base.store.executionHistory(run.sessionId(), run.id(), 0, 100));
            assertTrue(f.base.store.active(run));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_identity_block", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.cancelled'",
                            Integer.class,
                            id));
        }
    }
}
