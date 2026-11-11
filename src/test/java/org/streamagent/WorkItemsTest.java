package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class WorkItemsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static class Fixture extends ApiPlatformTest.Fixture {
        final ApplicationTenants tenants;
        final WorkItems work;
        final ApiAccess.Issued credential;
        final ApiAccess.Principal caller;

        Fixture(String backend) throws Exception {
            super(backend);
            client("alpha");
            credential = key("alpha");
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            tenants =
                    new ApplicationTenants(
                            base.db,
                            governance,
                            new org.streamagent.domain.admin.AdminAudit(
                                    base.db, ApiPlatformTest.JSON));
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("tenants", tenants);
            ReflectionTestUtils.setField(
                    access, "applicationTenants", beans.getBeanProvider(ApplicationTenants.class));
            ReflectionTestUtils.setField(
                    governance,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            var policy = tenants.get("alpha");
            tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            true,
                            false,
                            policy.revision(),
                            policy.tenant(),
                            policy.subject(),
                            100,
                            100),
                    "fixture");
            caller = access.authenticate(credential.apiKey(), "work:write");
            work =
                    new WorkItems(
                            access,
                            tasks,
                            base.db,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            base.store);
        }

        String create(String goal) {
            return (String) work.create(caller, UUID.randomUUID().toString(), goal).get("id");
        }

        long revision(String id) {
            return ((Number) work.view(caller, id).get("revision")).longValue();
        }

        String append(String id) {
            return (String)
                    work.append(caller, id, UUID.randomUUID().toString(), revision(id), "follow up")
                            .get("input_id");
        }

        Map<String, Object> dispatch(String id, String input) {
            return work.dispatch(caller, id, input, revision(id), request());
        }

        String task(Map<String, Object> receipt) {
            return (String) ((Map<?, ?>) receipt.get("task")).get("id");
        }

        void complete(String task) {
            String run =
                    base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var claimed = base.store.claim(run, "fixture", 60000);
            assertNotNull(claimed);
            base.store.complete(claimed, "{\"answer\":\"ok\"}");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void consoleExecutionIsReadOnlyAndBoundToExactWorkAndClient(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String work = f.create("review"), other = f.create("other");
            String input = f.append(work);
            String task = f.task(f.dispatch(work, input));
            var running = f.work.adminExecution("alpha", work, task);
            assertEquals("QUEUED", ((Map<?, ?>) running.get("execution")).get("status"));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.work.adminExecution("alpha", other, task))
                            .status);
            f.client("bravo");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.work.adminExecution("bravo", work, task))
                            .status);
            f.complete(task);
            var complete = f.work.adminExecution("alpha", work, task);
            assertEquals(true, complete.get("result_available"));
            assertNotNull(complete.get("result"));
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            var page = f.work.adminList("alpha", null, 100);
            assertTrue(
                    ((List<Map<String, Object>>) page.get("items"))
                            .stream()
                                    .allMatch(
                                            w ->
                                                    w.containsKey("attention_count")
                                                            && w.containsKey("active_count")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void idleTrackingDoesNotConsumeExecutionCapacity(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            ReflectionTestUtils.setField(f.work, "maxScopeOpen", 1);
            ReflectionTestUtils.setField(f.work, "maxScopeRetained", 3);
            String first = f.create("first"), second = f.create("second");
            f.append(first);
            assertEquals(
                    "WORK_CAPACITY_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.append(second)).code);
            f.work.transition(
                    f.caller,
                    first,
                    "archive",
                    f.revision(first),
                    "ARCHIVE",
                    "Source closed; retain history");
            f.append(second);
            f.work.transition(
                    f.caller, first, "resume", f.revision(first), "RESUME", "Source reopened");
            assertEquals("OPEN", f.work.view(f.caller, first).get("status"));
            assertEquals(
                    "WORK_CAPACITY_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.append(first)).code);
            f.create("third");
            assertEquals(
                    "WORK_STORAGE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.create("fourth")).code);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_history WHERE action='ARCHIVE'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void routingTransfersCapacityAndRefusalRollsBack(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            ReflectionTestUtils.setField(f.work, "maxScopeOpen", 1);
            String source = f.create("source"),
                    target = f.create("target"),
                    input = f.append(source);
            f.work.disposition(
                    f.caller,
                    source,
                    input,
                    "return",
                    f.revision(source),
                    "RETURN",
                    null,
                    0,
                    "handoff");
            f.work.disposition(
                    f.caller,
                    source,
                    input,
                    "route",
                    f.revision(source),
                    "ROUTE",
                    target,
                    f.revision(target),
                    "transfer");
            assertEquals("PENDING", f.work.input(f.caller, target, input).get("state"));
            assertEquals(
                    "WORK_CAPACITY_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.append(source)).code);
            String second = f.append(target);
            f.work.disposition(
                    f.caller,
                    target,
                    input,
                    "return2",
                    f.revision(target),
                    "RETURN",
                    null,
                    0,
                    "handoff");
            assertEquals(
                    "WORK_CAPACITY_LIMITED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.disposition(
                                                    f.caller,
                                                    target,
                                                    input,
                                                    "refused",
                                                    f.revision(target),
                                                    "ROUTE",
                                                    source,
                                                    f.revision(source),
                                                    "source still occupied"))
                            .code);
            assertEquals("RETURNED", f.work.input(f.caller, target, input).get("state"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void idempotentDispatchIsPrivateAndDurable(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var created = f.work.create(f.caller, "goal", "plan menu");
            String id = (String) created.get("id");
            assertEquals(created, f.work.create(f.caller, "goal", "plan menu"));
            assertEquals(
                    409,
                    assertThrows(ApiProblem.class, () -> f.work.create(f.caller, "goal", "changed"))
                            .status);
            var input = f.work.append(f.caller, id, "event", 1, "no seafood");
            assertEquals(input, f.work.append(f.caller, id, "event", 1, "no seafood"));
            String inputId = (String) input.get("input_id");
            assertEquals("no seafood", f.work.input(f.caller, id, inputId).get("body"));
            // A public caller cannot pre-create the private work dispatch namespace.
            var unrelated = f.tasks.submit(f.caller, "work." + inputId, f.request());
            var task = f.dispatch(id, inputId);
            assertNotEquals(unrelated.get("id"), f.task(task));
            assertEquals(task, f.work.dispatch(f.caller, id, inputId, 2, f.request()));
            assertEquals(
                    2,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_attempt", Integer.class));
            var restored =
                    new WorkItems(
                            f.access,
                            f.tasks,
                            f.base.db,
                            (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"),
                            f.base.store);
            assertEquals(3L, ((Number) restored.view(f.caller, id).get("revision")).longValue());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void handbackRoutesExactlyOnceWithoutCrossingIdentity(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String a = f.create("menu"), b = f.create("another goal"), input = f.append(a);
            f.work.disposition(
                    f.caller,
                    a,
                    input,
                    "return",
                    f.revision(a),
                    "RETURN",
                    null,
                    0,
                    "outside scope");
            assertEquals("ROUTING", f.work.view(f.caller, a).get("stage"));
            long rev = f.revision(a);
            var receipt =
                    f.work.disposition(
                            f.caller,
                            a,
                            input,
                            "route",
                            rev,
                            "ROUTE",
                            b,
                            f.revision(b),
                            "belongs there");
            assertEquals(
                    receipt,
                    f.work.disposition(
                            f.caller, a, input, "route", rev, "ROUTE", b, 1, "belongs there"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.work.input(f.caller, a, input)).status);
            assertEquals("PENDING", f.work.input(f.caller, b, input).get("state"));
            assertTrue(
                    ((List<?>) f.work.view(f.caller, a).get("history"))
                            .stream()
                                    .anyMatch(
                                            e ->
                                                    "belongs there"
                                                            .equals(
                                                                    ((Map<?, ?>) e)
                                                                            .get("reason"))));
            var foreign =
                    f.access.authenticate(f.credential.apiKey(), "work:write", "family:A", "Alice");
            assertEquals(404, assertThrows(ApiProblem.class, () -> f.work.view(foreign, a)).status);
            String privateWork = (String) f.work.create(foreign, "private", "private").get("id");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.disposition(
                                                    f.caller,
                                                    b,
                                                    input,
                                                    "cross",
                                                    f.revision(b),
                                                    "ROUTE",
                                                    privateWork,
                                                    1,
                                                    "forbidden"))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void reportAttentionAnswerAndResumeFormAControlledLoop(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String work = f.create("goal"), input = f.append(work);
            var dispatch = f.dispatch(work, input);
            String attempt = (String) dispatch.get("attempt_id");
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.report(
                                                    f.caller,
                                                    work,
                                                    "premature",
                                                    f.revision(work),
                                                    attempt,
                                                    "READY",
                                                    "not done"))
                            .status);
            f.complete(f.task(dispatch));
            long rev = f.revision(work);
            var report =
                    f.work.report(
                            f.caller,
                            work,
                            "question",
                            rev,
                            attempt,
                            "WAITING_INPUT",
                            "Which version?");
            assertEquals(
                    report,
                    f.work.report(
                            f.caller,
                            work,
                            "question",
                            rev,
                            attempt,
                            "WAITING_INPUT",
                            "Which version?"));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.report(
                                                    f.caller,
                                                    work,
                                                    "replacement",
                                                    f.revision(work),
                                                    attempt,
                                                    "READY",
                                                    "overwrite question"))
                            .status);
            assertEquals("WAITING_INPUT", f.work.view(f.caller, work).get("stage"));
            String attention = (String) report.get("attention_id");
            var answer =
                    f.work.answer(
                            f.caller, work, attention, "answer", f.revision(work), "version two");
            String next = (String) answer.get("input_id");
            assertEquals("version two", f.work.input(f.caller, work, next).get("body"));
            var second = f.dispatch(work, next);
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.report(
                                                    f.caller,
                                                    work,
                                                    "stale",
                                                    f.revision(work),
                                                    attempt,
                                                    "READY",
                                                    "old"))
                            .status);
            f.complete(f.task(second));
            f.work.report(
                    f.caller,
                    work,
                    "ready",
                    f.revision(work),
                    (String) second.get("attempt_id"),
                    "READY",
                    "validated candidate");
            f.work.transition(
                    f.caller, work, "end", f.revision(work), "END", "accepted by backend");
            assertEquals("ENDED", f.work.view(f.caller, work).get("status"));
            f.work.transition(
                    f.caller, work, "resume", f.revision(work), "RESUME", "new follow-up");
            assertEquals("OPEN", f.work.view(f.caller, work).get("status"));
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_attempt", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void stopCancelsTaskAndCannotResumeOrAppend(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String work = f.create("goal"), input = f.append(work);
            var dispatch = f.dispatch(work, input);
            long rev = f.revision(work);
            var stopped = f.work.transition(f.caller, work, "stop", rev, "STOP", "user requested");
            assertEquals(
                    stopped,
                    f.work.transition(f.caller, work, "stop", rev, "STOP", "user requested"));
            assertEquals("CANCELLED", f.tasks.view(f.caller, f.task(dispatch)).get("status"));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.transition(
                                                    f.caller,
                                                    work,
                                                    "resume",
                                                    f.revision(work),
                                                    "RESUME",
                                                    "continue"))
                            .status);
            assertEquals(409, assertThrows(ApiProblem.class, () -> f.append(work)).status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentOwnershipAndDispatchCommitOnlyOneAttempt(String backend) throws Exception {
        try (var f = new Fixture(backend);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String work = f.create("goal"), input = f.append(work);
            long revision = f.revision(work);
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<Map<String, Object>>>();
            for (int i = 0; i < 6; i++)
                futures.add(
                        executor.submit(
                                () -> {
                                    start.await();
                                    return f.work.dispatch(
                                            f.caller, work, input, revision, f.request());
                                }));
            start.countDown();
            var ids = new HashSet<Object>();
            for (var future : futures) ids.add(future.get(15, TimeUnit.SECONDS).get("attempt_id"));
            assertEquals(1, ids.size());
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            String next = f.append(work);
            assertEquals(409, assertThrows(ApiProblem.class, () -> f.dispatch(work, next)).status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void commandRollbackAndExpiredWorkCannotLeakExecution(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String work = f.create("goal");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.append(work);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(1, f.revision(work));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input", Integer.class));
            String input = f.append(work);
            f.base.db.update(
                    "UPDATE agent_work_item SET deadline=? WHERE work_id=?",
                    f.base.store.now() - 1,
                    work);
            assertEquals("EXPIRED", f.work.view(f.caller, work).get("stage"));
            assertEquals(409, assertThrows(ApiProblem.class, () -> f.dispatch(work, input)).status);
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            f.work.transition(
                    f.caller,
                    work,
                    "expired-stop",
                    f.revision(work),
                    "STOP",
                    "cleanup after expiry");
            assertEquals("STOPPED", f.work.view(f.caller, work).get("status"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void listScopesAndRevokedKeysCannotMutate(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            f.create("one");
            f.create("two");
            var page = f.work.list(f.caller, null, 1);
            assertEquals(1, ((List<?>) page.get("items")).size());
            assertNotNull(page.get("next_cursor"));
            assertEquals(
                    1,
                    ((List<?>)
                                    f.work.list(f.caller, (String) page.get("next_cursor"), 1)
                                            .get("items"))
                            .size());
            var privateCaller =
                    f.access.authenticate(f.credential.apiKey(), "work:write", "family:a", "Alice");
            f.work.create(privateCaller, "private", "secret");
            assertEquals(2, ((List<?>) f.work.list(f.caller, null, 100).get("items")).size());
            f.access.revoke("alpha", f.credential.credential().id(), "admin");
            assertEquals(401, assertThrows(ApiProblem.class, () -> f.create("revoked")).status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledIdentityCannotCreateAndDispatchDeadlineCannotOutliveWork(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var scoped =
                    f.access.authenticate(f.credential.apiKey(), "work:write", "family:A", "Alice");
            String work = (String) f.work.create(scoped, "deadline", "goal", 60).get("id");
            long deadline = ((Number) f.work.view(scoped, work).get("deadline")).longValue();
            String input = (String) f.work.append(scoped, work, "input", 1, "body").get("input_id");
            var dispatch = f.work.dispatch(scoped, work, input, 2, f.request());
            long taskDeadline =
                    f.base.db.queryForObject(
                            "SELECT deadline FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            f.task(dispatch));
            assertTrue(taskDeadline <= deadline);
            var policy = f.tenants.get("alpha");
            f.tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            false,
                            true,
                            policy.revision(),
                            policy.tenant(),
                            policy.subject(),
                            100,
                            100),
                    "fixture");
            assertEquals(
                    "BUSINESS_TENANCY_DISABLED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.work.create(scoped, "disabled", "new goal"))
                            .code);
            assertEquals(
                    "BUSINESS_SCOPE_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.create("legacy")).code);
            assertEquals(work, f.work.view(scoped, work).get("id"));
        }
    }
}
