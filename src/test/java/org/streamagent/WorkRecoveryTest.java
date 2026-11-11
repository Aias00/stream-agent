package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;

import java.util.*;

class WorkRecoveryTest {
    @Test
    void recoveryIsDurableScopedIdempotentAndDoesNotOpenHumanAttention() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("goal");
            long revision = f.revision(work), due = System.currentTimeMillis() + 60000;
            var receipt =
                    f.work.recovery(
                            f.caller,
                            work,
                            "recover",
                            revision,
                            "RECOVERING",
                            "MODEL_RATE_LIMITED",
                            due,
                            1);
            assertEquals(
                    receipt,
                    f.work.recovery(
                            f.caller,
                            work,
                            "recover",
                            revision,
                            "RECOVERING",
                            "MODEL_RATE_LIMITED",
                            due,
                            1));
            assertEquals("RECOVERING", f.work.view(f.caller, work).get("stage"));
            assertTrue(((List<?>) f.work.view(f.caller, work).get("attention")).isEmpty());
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            var another =
                    new WorkItems(
                            f.access,
                            f.tasks,
                            f.base.db,
                            (org.streamagent.domain.security.TenantGovernance)
                                    org.springframework.test.util.ReflectionTestUtils.getField(
                                            f.tasks, "governance"),
                            f.base.store);
            assertEquals("RECOVERING", another.view(f.caller, work).get("stage"));
            var foreign =
                    f.access.authenticate(f.credential.apiKey(), "work:write", "other", "subject");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.recovery(
                                                    foreign,
                                                    work,
                                                    "foreign",
                                                    f.revision(work),
                                                    "BLOCKED",
                                                    "MODEL_AUTH_REJECTED",
                                                    0,
                                                    1))
                            .status);
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.transition(
                                                    f.caller,
                                                    work,
                                                    "end",
                                                    f.revision(work),
                                                    "END",
                                                    "not finished"))
                            .status);
            f.work.recovery(f.caller, work, "resolved", f.revision(work), "RESOLVED", "NONE", 0, 1);
            assertEquals("IDLE", f.work.view(f.caller, work).get("stage"));
        }
    }

    @Test
    void retryRefusesUncertainOrCompletedWritesAndDoesNotDuplicateEffects() throws Exception {
        for (String status : List.of("UNKNOWN", "COMPLETED"))
            for (boolean expired : List.of(false, true))
                try (var f = new WorkItemsTest.Fixture("h2")) {
                    String work = f.create("goal"), input = f.append(work);
                    String task = f.task(f.dispatch(work, input));
                    String run =
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    task);
                    var claimed = f.base.store.claim(run, "fixture", 60000);
                    f.base.db.update(
                            "INSERT INTO"
                                + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at,finished_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            UUID.randomUUID().toString(),
                            run,
                            claimed.sessionId(),
                            claimed.epoch(),
                            0,
                            "call",
                            "write_fixture",
                            "a".repeat(64),
                            "b".repeat(64),
                            1,
                            status,
                            "{}",
                            System.currentTimeMillis(),
                            System.currentTimeMillis());
                    if (expired) {
                        f.base.db.update(
                                "UPDATE agent_api_task SET deadline=? WHERE task_id=?",
                                f.base.store.now() - 1,
                                task);
                        f.tasks.expire();
                    } else
                        f.base.store.fail(claimed, "MODEL_UPSTREAM_ERROR", "Safe classification");
                    assertEquals(
                            "WORK_RETRY_OUTCOME_UNKNOWN",
                            assertThrows(
                                            ApiProblem.class,
                                            () ->
                                                    f.work.retry(
                                                            f.caller,
                                                            work,
                                                            input,
                                                            "unsafe",
                                                            f.revision(work)))
                                    .code);
                    assertEquals(
                            1,
                            f.base.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_work_input WHERE work_id=?",
                                    Integer.class,
                                    work));
                }
    }

    @Test
    void expiryCanRetryButExplicitCancellationCannot() throws Exception {
        for (boolean expired : List.of(false, true))
            try (var f = new WorkItemsTest.Fixture("h2")) {
                String work = f.create("goal"),
                        input = f.append(work),
                        task = f.task(f.dispatch(work, input));
                if (expired) {
                    f.base.db.update(
                            "UPDATE agent_api_task SET deadline=? WHERE task_id=?",
                            f.base.store.now() - 1,
                            task);
                    f.tasks.expire();
                    assertEquals("EXPIRED", f.tasks.view(f.caller, task).get("status"));
                    long revision = f.revision(work);
                    var retry = f.work.retry(f.caller, work, input, "retry-expiry", revision);
                    assertEquals(
                            retry, f.work.retry(f.caller, work, input, "retry-expiry", revision));
                    assertNotEquals(task, f.task(f.dispatch(work, (String) retry.get("input_id"))));
                } else {
                    f.tasks.cancel(f.caller, task);
                    assertEquals(
                            "WORK_RETRY_STATE_MISMATCH",
                            assertThrows(
                                            ApiProblem.class,
                                            () ->
                                                    f.work.retry(
                                                            f.caller,
                                                            work,
                                                            input,
                                                            "retry-cancel",
                                                            f.revision(work)))
                                    .code);
                }
            }
    }

    @Test
    void retryKeepsFailedTaskAndCreatesOneSuccessorWithLineage() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("goal"), input = f.append(work);
            var dispatch = f.dispatch(work, input);
            String task = f.task(dispatch);
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var claimed = f.base.store.claim(run, "fixture", 60000);
            f.base.store.fail(claimed, "MODEL_UPSTREAM_ERROR", "Fixed safe failure");
            long revision = f.revision(work);
            var retry = f.work.retry(f.caller, work, input, "retry", revision);
            assertEquals(retry, f.work.retry(f.caller, work, input, "retry", revision));
            assertEquals("FAILED", f.tasks.view(f.caller, task).get("status"));
            var next = f.work.input(f.caller, work, (String) retry.get("input_id"));
            assertEquals(input, next.get("parent_input_id"));
            assertEquals(input, next.get("lineage_root"));
            assertEquals(1, ((Number) next.get("lineage_depth")).intValue());
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.retry(
                                                    f.caller,
                                                    work,
                                                    input,
                                                    "duplicate",
                                                    f.revision(work)))
                            .status);
            assertNotEquals(task, f.task(f.dispatch(work, (String) retry.get("input_id"))));
        }
    }
}
