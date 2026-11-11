package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;

import java.util.*;

class ApplicationSchedulesTest {
    static ApplicationSchedules service(ApiPlatformTest.Fixture f) {
        var service =
                new ApplicationSchedules(
                        f.base.db,
                        new TransactionTemplate(
                                new DataSourceTransactionManager(f.base.db.getDataSource())),
                        f.access,
                        new AdminAudit(f.base.db, ApiPlatformTest.JSON));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "wheelEnabled", false);
        return service;
    }

    @Test
    void centralClockPreventsOverlapAndPersistsIdempotentReceipt() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var key = f.key("alpha");
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "daily",
                    new ApplicationSchedules.Configuration(
                            0, "merge:apache/shenyu", "", "", true, 86400, 0),
                    "admin");
            String token = UUID.randomUUID().toString();
            var run = s.claim(caller, List.of("merge:apache/shenyu"), token);
            assertEquals(
                    run.get("run_id"),
                    s.claim(caller, List.of("merge:apache/shenyu"), token).get("run_id"));
            assertNotNull(run.get("run_id"));
            assertEquals(true, s.claim(caller, List.of("merge:apache/shenyu")).get("empty"));
            s.updateRun(
                    caller,
                    (String) run.get("run_id"),
                    (String) run.get("lease_token"),
                    true,
                    null,
                    null);
            var result =
                    s.updateRun(
                            caller,
                            (String) run.get("run_id"),
                            (String) run.get("lease_token"),
                            false,
                            true,
                            "OK");
            s.updateRun(
                    caller,
                    (String) run.get("run_id"),
                    (String) run.get("lease_token"),
                    false,
                    true,
                    "OK");
            assertEquals("COMPLETED", result.get("status"));
            assertTrue(
                    ((Number) result.get("next_run_at")).longValue()
                            > System.currentTimeMillis() + 86300000);
            assertEquals(true, s.claim(caller, List.of("merge:apache/shenyu")).get("empty"));
        }
    }

    @Test
    void expiredLeaseNeverReexecutesAndOperatorMustReconcile() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, 0),
                    "admin");
            var run = s.claim(caller, List.of("process"));
            String id = (String) run.get("run_id");
            assertThrows(
                    ApiProblem.class, () -> s.reconcile("alpha", "job", id, "checked", "admin"));
            f.base.db.update(
                    "UPDATE agent_application_schedule_run SET lease_until=1 WHERE run_id=?", id);
            assertEquals(true, s.claim(caller, List.of("process")).get("empty"));
            assertEquals(
                    "UNKNOWN",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_application_schedule_run WHERE run_id=?",
                            String.class,
                            id));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.updateRun(
                                    caller,
                                    id,
                                    (String) run.get("lease_token"),
                                    false,
                                    true,
                                    "OK"));
            assertThrows(ApiProblem.class, () -> s.reconcile("alpha", "job", id, "", "admin"));
            s.reconcile(
                    "alpha", "job", id, "Verified external receipt and executor stopped", "admin");
            assertNull(s.view("alpha", "job").get("active_run"));
        }
    }

    @Test
    void scopePauseAndRevisionAreEnforced() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            0, "process", "tenant", "other", true, 30, 0),
                    "admin");
            assertEquals(true, s.claim(caller, List.of("process")).get("empty"));
            s.save(
                    "alpha",
                    "mine",
                    new ApplicationSchedules.Configuration(0, "process", "", "", false, 30, 0),
                    "admin");
            assertEquals(true, s.claim(caller, List.of("process")).get("empty"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.save(
                                    "alpha",
                                    "mine",
                                    new ApplicationSchedules.Configuration(
                                            0, "process", "", "", true, 30, 0),
                                    "admin"));
            s.save(
                    "alpha",
                    "mine",
                    new ApplicationSchedules.Configuration(1, "process", "", "", true, 30, 0),
                    "admin");
            var run = s.claim(caller, List.of("process"));
            assertNotNull(run.get("run_id"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.updateRun(
                                    caller,
                                    (String) run.get("run_id"),
                                    "wrong",
                                    false,
                                    true,
                                    "OK"));
        }
    }

    @Test
    void taskKeyCannotClaimAndDifferentUserCannotComplete() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var narrow =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), System.currentTimeMillis() + 3600000),
                            "admin");
            var caller = f.access.authenticate(narrow.apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, 0),
                    "admin");
            assertThrows(ApiProblem.class, () -> s.claim(caller, List.of("process")));
            var full = f.access.authenticate(f.key("alpha").apiKey(), "schedules:execute");
            var run = s.claim(full, List.of("process"));
            var wrong =
                    new ApiAccess.Principal(
                            full.clientId(),
                            full.keyId(),
                            full.scopes(),
                            "other-tenant",
                            "someone-else");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.updateRun(
                                    wrong,
                                    (String) run.get("run_id"),
                                    (String) run.get("lease_token"),
                                    false,
                                    true,
                                    "OK"));
        }
    }
}
