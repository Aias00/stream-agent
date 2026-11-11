package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.access.ApiTasks;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.persistence.DatabaseClock;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Deterministic DB/JVM clock disagreement, with real task/session rows and no external I/O. */
class ApiServiceIdentityClockTest {
    @ParameterizedTest
    @CsvSource({"1,-300000", "2,-300000", "1,300000", "2,300000"})
    void serviceAdmissionClaimAndExpiryShareTheDatabaseDeadline(int protocol, long databaseOffset)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var caller = f.caller();
            var clock = new AtomicLong(System.currentTimeMillis() + databaseOffset);
            try (var database = mockStatic(DatabaseClock.class)) {
                database.when(() -> DatabaseClock.now(any())).thenAnswer(ignored -> clock.get());
                String capability = protocol == 1 ? "generate.text" : "read.public",
                        version = protocol == 1 ? "1" : "2",
                        agent = protocol == 1 ? "generate" : "reader";
                // The public v2 one-second deadline exercises the original early-rejection failure.
                var request =
                        new ApiTasks.Request(
                                capability,
                                version,
                                ApiAgentTaskAccessTest.node("{\"text\":\"hello\"}"),
                                ApiAgentTaskAccessTest.JSON.createObjectNode(),
                                Set.of(),
                                protocol == 1 ? null : 1);
                var task = f.tasks.submit(caller, "clock", request, protocol);
                String taskId = (String) task.get("id"), session = f.session(task);
                long deadline = ((Number) task.get("deadline")).longValue();
                assertTrue(deadline > clock.get());
                String runId =
                        f.base.db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                taskId);
                var identity = f.security.identity(session);
                assertEquals(deadline, identity.expiresAt());
                assertTrue(f.security.allowsAgent(identity, agent));
                assertDoesNotThrow(
                        () -> f.security.requireCaller(session, identity, "runs:execute", false));
                assertDoesNotThrow(() -> f.security.bind(session, identity));
                var run = f.base.store.claim(runId, "clock-worker", 300000);
                assertNotNull(run);
                clock.set(deadline - 1);
                assertDoesNotThrow(() -> f.security.identity(session));
                assertTrue(f.base.store.active(run));
                assertTrue(f.base.store.renew(run, 60000));
                clock.set(deadline);
                assertFalse(f.security.allowsAgent(identity, agent));
                assertEquals(
                        "unauthorized",
                        assertThrows(
                                        DurableStore.ProtocolException.class,
                                        () -> f.security.identity(session))
                                .code);
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> f.security.requireCaller(session, identity, "runs:execute", false));
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> f.security.bind(session, identity));
                assertFalse(f.base.store.active(run));
                assertFalse(f.base.store.renew(run, 60000));
                f.tasks.expire();
                assertEquals("EXPIRED", f.tasks.view(caller, taskId, protocol).get("status"));
                assertEquals(
                        "TASK_DEADLINE_EXCEEDED",
                        f.tasks.view(caller, taskId, protocol).get("error"));
                f.base.store.complete(run, "{\"answer\":\"late\"}");
                assertEquals("EXPIRED", f.tasks.view(caller, taskId, protocol).get("status"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {-300000, 300000})
    void ordinaryIdentitiesKeepJvmExpiryEvenWhenTheApiClockDiffers(long databaseOffset)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            long at = System.currentTimeMillis();
            var live =
                    new SessionSecurity.Identity(
                            "native-tenant",
                            "user",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            at + 60000);
            var expired =
                    new SessionSecurity.Identity(
                            live.tenant(), live.user(), live.permissions(), Map.of(), at - 1000);
            try (var database = mockStatic(DatabaseClock.class)) {
                database.when(() -> DatabaseClock.now(any())).thenReturn(at + databaseOffset);
                var credentials = f.base.store.create("native-clock", live, "generate");
                String session = credentials.session_id();
                assertEquals(live, f.security.identity(session));
                assertTrue(f.security.allowsAgent(live, "generate"));
                assertDoesNotThrow(
                        () -> f.security.requireCaller(session, live, "runs:execute", false));
                assertFalse(f.security.allowsAgent(expired, "generate"));
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> f.security.bind(session, expired));
                assertThrows(
                        DurableStore.ProtocolException.class,
                        () -> f.security.requireCaller(session, expired, "runs:execute", false));
                f.base.db.update(
                        "UPDATE agent_session SET identity_json=?,identity_expires_at=? WHERE"
                                + " session_id=?",
                        ApiAgentTaskAccessTest.JSON.writeValueAsString(expired),
                        expired.expiresAt(),
                        session);
                assertThrows(
                        DurableStore.ProtocolException.class, () -> f.security.identity(session));
            }
        }
    }
}
