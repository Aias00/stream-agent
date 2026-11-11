package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;

class WorkWakeupsTest {
    WorkWakeups wakeups(WorkItemsTest.Fixture f) {
        return new WorkWakeups(
                f.work,
                f.base.db,
                f.base.store,
                f.access,
                (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"));
    }

    Map<String, Object> schedule(
            WorkItemsTest.Fixture f, WorkWakeups timers, String work, String input, String key) {
        return timers.schedule(
                f.caller,
                work,
                UUID.randomUUID().toString(),
                f.revision(work),
                key,
                input,
                f.base.store.now() + 60000,
                "Check the external condition, do not assume it completed");
    }

    void due(WorkItemsTest.Fixture f) {
        f.base.db.update(
                "UPDATE agent_work_wakeup SET due_at=0,next_check_at=0 WHERE status='SCHEDULED'");
    }

    @Test
    void concurrentWorkersFireOnceWithoutModelDispatchAndPreserveLineage() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2");
                var executor = Executors.newFixedThreadPool(2)) {
            String work = f.create("wait for external state"), input = f.append(work);
            var timers = wakeups(f);
            var first =
                    timers.schedule(
                            f.caller,
                            work,
                            "schedule",
                            f.revision(work),
                            "external",
                            input,
                            f.base.store.now() + 60000,
                            "Check state");
            long revision = f.revision(work);
            assertEquals(
                    first,
                    timers.schedule(
                            f.caller,
                            work,
                            "schedule",
                            revision - 1,
                            "external",
                            input,
                            ((Number) first.get("due_at")).longValue(),
                            "Check state"));
            assertEquals(0, timers.sweep().fired());
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.transition(
                                                    f.caller,
                                                    work,
                                                    "end",
                                                    revision,
                                                    "END",
                                                    "not finished"))
                            .status);
            due(f);
            var second = wakeups(f);
            var a = executor.submit(timers::sweep);
            var b = executor.submit(second::sweep);
            assertEquals(
                    1, a.get(10, TimeUnit.SECONDS).fired() + b.get(10, TimeUnit.SECONDS).fired());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input", Integer.class));
            var child =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_work_input WHERE parent_input_id=?", input);
            assertEquals(input, child.get("lineage_root"));
            assertEquals(1, ((Number) child.get("lineage_depth")).intValue());
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(0, wakeups(f).sweep().fired());
            assertTrue(f.work.view(f.caller, work).containsKey("wakeups"));
        }
    }

    @Test
    void replacementCancellationScopeAndStopDoNotLeaveStaleWakeups() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("goal"), input = f.append(work);
            var timers = wakeups(f);
            schedule(f, timers, work, input, "ci");
            var latest = schedule(f, timers, work, input, "ci");
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_wakeup WHERE status='SUPERSEDED'",
                            Integer.class));
            String other = f.create("other");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> schedule(f, timers, other, input, "cross-source"))
                            .status);
            var stranger =
                    new ApiAccess.Principal(
                            f.caller.clientId(),
                            f.caller.keyId(),
                            f.caller.scopes(),
                            "other-tenant",
                            "other-user");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            timers.cancel(
                                                    stranger,
                                                    work,
                                                    "cross",
                                                    f.revision(work),
                                                    "ci",
                                                    "no"))
                            .status);
            long revision = f.revision(work);
            var cancelled =
                    timers.cancel(
                            f.caller, work, "cancel", revision, "ci", "condition no longer needed");
            assertEquals(
                    cancelled,
                    timers.cancel(
                            f.caller,
                            work,
                            "cancel",
                            revision,
                            "ci",
                            "condition no longer needed"));
            due(f);
            assertEquals(0, timers.sweep().fired());
            schedule(f, timers, work, input, "next");
            f.work.transition(f.caller, work, "stop", f.revision(work), "STOP", "stop waiting");
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_wakeup WHERE status='SCHEDULED'",
                            Integer.class));
            assertEquals(0, timers.sweep().fired());
        }
    }

    @Test
    void currentPolicyExpiryAndContinuationDepthAreEnforced() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("goal"), input = f.append(work);
            var timers = wakeups(f);
            schedule(f, timers, work, input, "retry");
            due(f);
            var client = f.access.client(f.caller.clientId());
            f.access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            false,
                            client.revision(),
                            client.grants(),
                            client.scopes(),
                            client.maxPending(),
                            client.maxRunning(),
                            client.requestsPerMinute(),
                            client.dailyTokens(),
                            client.maxTaskSeconds()),
                    "test");
            assertEquals(1, timers.sweep().blocked());
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input", Integer.class));
            assertEquals(
                    "APPLICATION_DISABLED",
                    f.base.db.queryForObject(
                            "SELECT last_error FROM agent_work_wakeup", String.class));
            client = f.access.client(client.id());
            f.access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            client.grants(),
                            client.scopes(),
                            client.maxPending(),
                            client.maxRunning(),
                            client.requestsPerMinute(),
                            client.dailyTokens(),
                            client.maxTaskSeconds()),
                    "test");
            f.base.db.update("UPDATE agent_work_input SET lineage_depth=7 WHERE input_id=?", input);
            due(f);
            assertEquals(1, timers.sweep().fired());
            String child =
                    f.base.db.queryForObject(
                            "SELECT input_id FROM agent_work_wakeup", String.class);
            assertEquals(
                    "WORK_LINEAGE_LIMITED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> schedule(f, timers, work, child, "too-deep"))
                            .code);
            String expired = f.create("expired"), source = f.append(expired);
            schedule(f, timers, expired, source, "old");
            f.base.db.update("UPDATE agent_work_item SET deadline=0 WHERE work_id=?", expired);
            due(f);
            assertEquals(0, timers.sweep().fired());
            assertEquals(
                    "CANCELLED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_work_wakeup WHERE work_id=?",
                            String.class,
                            expired));
        }
    }

    @Test
    void returningInputCancelsItsWakeupsAndAnswerDoesNotResetLineage() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("goal"), input = f.append(work);
            var timers = wakeups(f);
            schedule(f, timers, work, input, "follow-up");
            f.work.disposition(
                    f.caller,
                    work,
                    input,
                    "return",
                    f.revision(work),
                    "RETURN",
                    null,
                    0,
                    "wrong owner");
            due(f);
            assertEquals(0, timers.sweep().fired());
            String continued = f.create("ask"), original = f.append(continued);
            f.base.db.update(
                    "UPDATE agent_work_input SET lineage_depth=5 WHERE input_id=?", original);
            var attempt = f.dispatch(continued, original);
            f.complete(f.task(attempt));
            var report =
                    f.work.report(
                            f.caller,
                            continued,
                            "ask",
                            f.revision(continued),
                            (String) attempt.get("attempt_id"),
                            "WAITING_INPUT",
                            "Which option?");
            var answer =
                    f.work.answer(
                            f.caller,
                            continued,
                            (String) report.get("attention_id"),
                            "answer",
                            f.revision(continued),
                            "Use option A");
            var body = f.work.input(f.caller, continued, (String) answer.get("input_id"));
            assertEquals(original, body.get("lineage_root"));
            assertEquals(original, body.get("parent_input_id"));
            assertEquals(5, ((Number) body.get("lineage_depth")).intValue());
        }
    }
}
