package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

/** Real H2 fixtures; all engines/providers are mocked and no online services are used. */
class ReviewReadOnlyStatusTest {
    static final String REPO = GenericAdmissionTest.REPO;
    static final String SECRET = "secret-/private/key-request-body";

    static class Fixture extends GenericAdmissionTest.Fixture {
        final ApiAccess.Principal caller;
        final ReviewConsole console;
        final String scope;

        Fixture() throws Exception {
            var policy = tenants.get("alpha");
            var limits = new ApplicationTenants.Limits(100, 100, 1000, 1000000, 31000000);
            tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha", true, false, policy.revision(), limits, limits, 100, 100),
                    "fixture");
            caller =
                    access.authenticate(
                            credential.apiKey(),
                            "reviews:read",
                            "fixture-tenant",
                            "fixture-subject");
            reviews.configure(
                    caller,
                    REPO,
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", true));
            base.db.update(
                    "UPDATE agent_review_consumer SET scope_key=? WHERE repository=?",
                    ReviewStore.scope(caller),
                    REPO);
            console =
                    new ReviewConsole(
                            reviews,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"));
            scope = ReviewStore.scope(caller);
            base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.extract'");
            base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.unquote'");
            base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS SHA2 FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.sha2'");
            // As in UnifiedRoleLoginHttpTest: keep the quarantine predicate intact and adapt
            // only MySQL's encoding-qualified CHAR cast to H2's UTF-8 VARCHAR syntax.
            var h2ReviewDb =
                    new org.springframework.jdbc.core.JdbcTemplate(base.db.getDataSource()) {
                        @Override
                        public List<Map<String, Object>> queryForList(String sql, Object... args) {
                            return super.queryForList(
                                    sql.replace(" AS CHAR CHARACTER SET utf8mb4", " AS VARCHAR"),
                                    args);
                        }
                    };
            ReflectionTestUtils.setField(reviews, "db", h2ReviewDb);
        }

        @Override
        String event(long number) {
            return (String)
                    reviews.admit(
                                    caller,
                                    ApiPlatformTest.JSON.valueToTree(
                                            Map.of(
                                                    "repository",
                                                    REPO,
                                                    "number",
                                                    number,
                                                    "kind",
                                                    "PR",
                                                    "title",
                                                    "offline fixture",
                                                    "head_sha",
                                                    "b".repeat(40),
                                                    "base_sha",
                                                    "c".repeat(40),
                                                    "state",
                                                    "open")),
                                    null,
                                    null)
                            .get("event_id");
        }

        @Override
        String dispatchReview(String event) {
            return (String) business.advance(caller, event).get("task_id");
        }

        void prep(String event, String status, String code) {
            base.db.update(
                    "INSERT INTO agent_review_preparation_failure VALUES(?,?,?,?,?,?,?,?,?,?)",
                    event,
                    scope,
                    status,
                    3,
                    1700000010000L,
                    code,
                    SECRET,
                    SECRET,
                    SECRET,
                    1700000000000L);
        }

        void state(String event, String state, String diagnostic) {
            base.db.update(
                    "UPDATE agent_review_event SET state=?,diagnostic=? WHERE event_id=?",
                    state,
                    diagnostic,
                    event);
        }

        String operation(String event, String task, String action, String status) {
            String op = UUID.randomUUID().toString(), delivery = UUID.randomUUID().toString();
            base.db.update(
                    "INSERT INTO agent_delivery_tool_call VALUES(?,?,?,?,?,'UNKNOWN',NULL,1,1)",
                    op,
                    task,
                    op,
                    "hash",
                    SECRET);
            base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,operation_id,updated_at)"
                        + " SELECT"
                        + " ?,scope_key,repository,item_number,event_id,head_sha,?,?,1,'UNKNOWN',?,1"
                        + " FROM agent_review_event WHERE event_id=?",
                    delivery,
                    action,
                    SECRET,
                    op,
                    event);
            if (status != null)
                base.db.update(
                        "INSERT INTO agent_delivery_reconciliation"
                            + " VALUES(?,?,'github_review_submit',?,2,3,1700000010000,?,?,?,1700000020000,1,1)",
                        op,
                        caller.clientId(),
                        status,
                        SECRET,
                        SECRET,
                        SECRET);
            return op;
        }

        Map<String, Object> page(ReviewReadOnlyStatus.Filters filters, int limit) {
            return console.list(scope, REPO, Long.MAX_VALUE, limit, filters);
        }

        List<Map<String, Object>> list(ReviewReadOnlyStatus.Filters filters, int limit) {
            return items(page(filters, limit));
        }

        Map<String, Object> detail(String event) {
            return reviews.view(caller, event);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> items(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }

    static Map<String, Object> status(Map<String, Object> event) {
        return object(event.get("read_only_status"));
    }

    static ReviewReadOnlyStatus.Filters filter(String kind, String value) {
        return switch (kind) {
            case "state" -> new ReviewReadOnlyStatus.Filters(value, null, null, null);
            case "supersession" -> new ReviewReadOnlyStatus.Filters(null, value, null, null);
            case "preparation" -> new ReviewReadOnlyStatus.Filters(null, null, value, null);
            default -> new ReviewReadOnlyStatus.Filters(null, null, null, value);
        };
    }

    @Test
    void absentLedgerIsAbsenceAndNoFilterPreservesBothEnvelopes() throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1);
            var before =
                    f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", id);
            var detail = f.detail(id);
            var projection = status(detail);
            assertTrue(object(projection.get("preparation")).isEmpty());
            assertEquals(List.of(), object(projection.get("reconciliation")).get("states"));
            assertEquals(List.of(), detail.get("preparation_failure"));
            assertEquals(
                    List.of(id),
                    f.reviews.list(f.caller, REPO).stream().map(e -> e.get("event_id")).toList());
            assertEquals(
                    List.of(id),
                    items(f.console.list(f.scope, REPO, Long.MAX_VALUE, 100)).stream()
                            .map(e -> e.get("event_id"))
                            .toList());
            assertEquals(
                    before,
                    f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", id));
            verifyNoInteractions(f.collector, f.evidence);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"NEWER_EVIDENCE", "SOURCE_CLOSED", "SOURCE_MERGED", "OTHER"})
    void supersessionUsesFixedSafeReasonsAndFilters(String reason) throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1);
            f.state(id, "SUPERSEDED", reason.equals("OTHER") ? SECRET : reason);
            var s = object(status(f.detail(id)).get("supersession"));
            assertEquals(reason, s.get("code"));
            assertFalse(ApiPlatformTest.JSON.writeValueAsString(s).contains(SECRET));
            assertEquals(id, f.list(filter("supersession", reason), 1).getFirst().get("event_id"));
            assertEquals(
                    id,
                    f.reviews
                            .list(f.caller, REPO, Long.MAX_VALUE, 1, filter("supersession", reason))
                            .getFirst()
                            .get("event_id"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RETRY", "HELD", "READY"})
    void preparationIsActiveOnlyWhileUnstartedAndWaiting(String ledger) throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1);
            f.prep(id, ledger, SECRET);
            f.state(
                    id,
                    ledger.equals("HELD") ? "PREPARATION_HELD" : "PENDING",
                    ledger.equals("RETRY") ? "PREPARATION_RETRY_WAIT" : "PREPARATION_RESUMED");
            var p = object(status(f.detail(id)).get("preparation"));
            assertEquals(ledger, p.get("status"));
            assertEquals(!ledger.equals("READY"), p.get("active"));
            assertEquals(3, p.get("attempts"));
            assertEquals(ledger.equals("RETRY") ? 1700000010000L : 0L, p.get("next_retry_at"));
            assertEquals("PREPARATION_UNAVAILABLE", p.get("code"));
            assertFalse(ApiPlatformTest.JSON.writeValueAsString(f.detail(id)).contains(SECRET));
            assertEquals(1, f.list(filter("preparation", ledger), 10).size());
            assertEquals(
                    1,
                    f.reviews
                            .list(f.caller, REPO, Long.MAX_VALUE, 10, filter("preparation", ledger))
                            .size());
            for (String state : List.of("SUPERSEDED", "RUNNING", "DONE", "FAILED")) {
                f.state(id, state, "NEWER_EVIDENCE");
                assertEquals(false, object(status(f.detail(id)).get("preparation")).get("active"));
                if (!ledger.equals("READY"))
                    assertTrue(f.list(filter("preparation", ledger), 10).isEmpty());
            }
        }
    }

    @Test
    void stalePreparationLedgerDoesNotLabelResumedOrAlreadyAcceptedEvents() throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1);
            f.prep(id, "RETRY", "REVIEW_SOURCE_FETCH_TIMEOUT");
            f.state(id, "PENDING", "PREPARATION_RESUMED");
            assertEquals(false, object(status(f.detail(id)).get("preparation")).get("active"));
            assertEquals(0L, object(status(f.detail(id)).get("preparation")).get("next_retry_at"));
            assertTrue(f.list(filter("preparation", "RETRY"), 100).isEmpty());
            f.state(id, "PENDING", "PREPARATION_RETRY_WAIT");
            f.base.db.update(
                    "UPDATE agent_review_event SET work_id='accepted' WHERE event_id=?", id);
            assertEquals(false, object(status(f.detail(id)).get("preparation")).get("active"));
            assertTrue(f.list(filter("preparation", "RETRY"), 100).isEmpty());
        }
    }

    @Test
    void knownCodesAreAllowlistedAndTaskFailuresDoNotCreatePreparationFailures() throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1);
            f.prep(id, "RETRY", "REVIEW_SOURCE_FETCH_TIMEOUT");
            f.state(id, "PENDING", "PREPARATION_RETRY_WAIT");
            assertEquals(
                    "REVIEW_SOURCE_FETCH_TIMEOUT",
                    object(status(f.detail(id)).get("preparation")).get("code"));
            String task = f.dispatchReview(id);
            f.base.db.update("UPDATE agent_run SET status='FAILED' WHERE run_id=?", f.run(task));
            assertEquals(false, object(status(f.detail(id)).get("preparation")).get("active"));
            assertTrue(f.list(filter("preparation", "RETRY"), 100).isEmpty());
            String noLedger = f.event(2);
            f.state(noLedger, "FAILED", "");
            assertTrue(object(status(f.detail(noLedger)).get("preparation")).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "HELD", "EXHAUSTED", "RECONCILED"})
    void reconciliationStatesArePreservedPerDeliveryAndSafe(String value) throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1),
                    task = f.dispatchReview(id),
                    op = f.operation(id, task, "COMMENT", value);
            var before =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_delivery_reconciliation WHERE operation_id=?", op);
            var detail = f.detail(id);
            var recon = object(status(detail).get("reconciliation"));
            assertEquals(List.of(value), recon.get("states"));
            var perDelivery =
                    object(items(detailWithItems(detail)).getFirst().get("reconciliation"));
            assertEquals(value, perDelivery.get("status"));
            assertEquals(2, perDelivery.get("attempts"));
            assertEquals(
                    value.equals("PENDING") ? 1700000010000L : 0L,
                    perDelivery.get("next_check_at"));
            assertFalse(ApiPlatformTest.JSON.writeValueAsString(detail).contains(SECRET));
            assertEquals(1, f.list(filter("reconciliation", value), 1).size());
            assertEquals(
                    1,
                    f.reviews
                            .list(
                                    f.caller,
                                    REPO,
                                    Long.MAX_VALUE,
                                    1,
                                    filter("reconciliation", value))
                            .size());
            assertEquals(
                    before,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_delivery_reconciliation WHERE operation_id=?",
                            op));
        }
    }

    static Map<String, Object> detailWithItems(Map<String, Object> detail) {
        return Map.of("items", detail.get("deliveries"));
    }

    @Test
    void anyOfMultipleDeliveriesMatchesBeforeLimitWithoutDuplicateEvents() throws Exception {
        try (var f = new Fixture()) {
            String old = f.event(1), task = f.dispatchReview(old);
            f.operation(old, task, "COMMENT", "PENDING");
            f.operation(old, task, "APPROVE", "RECONCILED");
            f.operation(old, task, "REQUEST_CHANGES", null);
            String newer = f.event(2), newTask = f.dispatchReview(newer);
            f.operation(newer, newTask, "COMMENT", "HELD");
            f.base.db.update("UPDATE agent_review_event SET created_at=10 WHERE event_id=?", old);
            f.base.db.update("UPDATE agent_review_event SET created_at=20 WHERE event_id=?", newer);
            var page = f.page(filter("reconciliation", "PENDING"), 1);
            assertEquals(List.of(old), items(page).stream().map(e -> e.get("event_id")).toList());
            assertEquals(10L, page.get("next_before"));
            assertTrue(
                    items(f.console.list(f.scope, REPO, 10, 1, filter("reconciliation", "PENDING")))
                            .isEmpty());
            assertEquals(
                    old,
                    f.reviews
                            .list(
                                    f.caller,
                                    REPO,
                                    Long.MAX_VALUE,
                                    1,
                                    filter("reconciliation", "PENDING"))
                            .getFirst()
                            .get("event_id"));
            var recon = object(status(f.detail(old)).get("reconciliation"));
            assertEquals(List.of("PENDING", "RECONCILED"), recon.get("states"));
            assertEquals(2, ((List<?>) recon.get("operations")).size());
            assertEquals(3, ((List<?>) f.detail(old).get("deliveries")).size());
            assertTrue(
                    object(
                                    items(detailWithItems(f.detail(old))).stream()
                                            .filter(d -> "REQUEST_CHANGES".equals(d.get("action")))
                                            .findFirst()
                                            .orElseThrow()
                                            .get("reconciliation"))
                            .isEmpty());
            assertEquals(1, f.list(filter("reconciliation", "RECONCILED"), 100).size());
        }
    }

    @Test
    void severalMatchingOperationsDoNotDuplicateEventsOrConsumePageSlots() throws Exception {
        try (var f = new Fixture()) {
            String old = f.event(1),
                    oldTask = f.dispatchReview(old),
                    newer = f.event(2),
                    newTask = f.dispatchReview(newer);
            for (String action : List.of("COMMENT", "APPROVE", "REQUEST_CHANGES"))
                f.operation(old, oldTask, action, "PENDING");
            for (String action : List.of("COMMENT", "APPROVE"))
                f.operation(newer, newTask, action, "PENDING");
            f.event(3);
            f.base.db.update("UPDATE agent_review_event SET created_at=10 WHERE event_id=?", old);
            f.base.db.update("UPDATE agent_review_event SET created_at=20 WHERE event_id=?", newer);
            var filter = filter("reconciliation", "PENDING");
            var page = f.page(filter, 2);
            assertEquals(
                    List.of(newer, old), items(page).stream().map(e -> e.get("event_id")).toList());
            assertEquals(10L, page.get("next_before"));
            assertEquals(
                    List.of(newer, old),
                    f.reviews.list(f.caller, REPO, Long.MAX_VALUE, 2, filter).stream()
                            .map(e -> e.get("event_id"))
                            .toList());
            assertTrue(items(f.console.list(f.scope, REPO, 10, 2, filter)).isEmpty());
            assertTrue(f.reviews.list(f.caller, REPO, 10, 2, filter).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "client",
                "taskClient",
                "sessionClient",
                "tenant",
                "subject",
                "scope",
                "repository",
                "number",
                "head",
                "task",
                "foreignOperation",
                "importedDelivery",
                "importedEvent"
            })
    void foreignOrCollidingAssociationsNeverEnrichOrMatch(String attack) throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1),
                    task = f.dispatchReview(id),
                    op = f.operation(id, task, "COMMENT", "PENDING");
            switch (attack) {
                case "client" ->
                        f.base.db.update(
                                "UPDATE agent_delivery_reconciliation SET client_id='foreign' WHERE"
                                        + " operation_id=?",
                                op);
                case "taskClient" -> {
                    f.client("beta");
                    f.base.db.update(
                            "UPDATE agent_api_task SET client_id='beta' WHERE task_id=?", task);
                }
                case "sessionClient" -> {
                    f.client("beta");
                    var policy = f.tenants.get("beta");
                    f.tenants.save(
                            new ApplicationTenants.Policy(
                                    "beta",
                                    true,
                                    false,
                                    policy.revision(),
                                    policy.tenant(),
                                    policy.subject(),
                                    100,
                                    100),
                            "fixture");
                    f.access.authenticate(
                            f.key("beta").apiKey(),
                            "reviews:read",
                            f.caller.businessTenant(),
                            f.caller.businessSubject());
                    f.base.db.update(
                            "UPDATE agent_api_session_scope SET client_id='beta' WHERE"
                                    + " session_id=(SELECT session_id FROM agent_api_task WHERE"
                                    + " task_id=?)",
                            task);
                }
                case "tenant" ->
                        f.base.db.update(
                                "UPDATE agent_api_session_scope SET business_tenant='foreign' WHERE"
                                        + " session_id=(SELECT session_id FROM agent_api_task WHERE"
                                        + " task_id=?)",
                                task);
                case "subject" ->
                        f.base.db.update(
                                "UPDATE agent_api_session_scope SET business_subject='foreign'"
                                        + " WHERE session_id=(SELECT session_id FROM agent_api_task"
                                        + " WHERE task_id=?)",
                                task);
                case "scope" ->
                        f.base.db.update(
                                "UPDATE agent_review_delivery SET scope_key='foreign' WHERE"
                                        + " operation_id=?",
                                op);
                case "repository" ->
                        f.base.db.update(
                                "UPDATE agent_review_delivery SET repository='foreign/repo' WHERE"
                                        + " operation_id=?",
                                op);
                case "number" ->
                        f.base.db.update(
                                "UPDATE agent_review_delivery SET item_number=999 WHERE"
                                        + " operation_id=?",
                                op);
                case "head" ->
                        f.base.db.update(
                                "UPDATE agent_review_delivery SET head_sha=? WHERE operation_id=?",
                                "a".repeat(40),
                                op);
                case "task" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET task_id='foreign' WHERE event_id=?",
                                id);
                case "foreignOperation" -> {
                    String other = f.event(2),
                            otherTask = f.dispatchReview(other),
                            otherOp = f.operation(other, otherTask, "COMMENT", "HELD");
                    f.base.db.update(
                            "UPDATE agent_review_delivery SET operation_id=? WHERE event_id=?",
                            otherOp,
                            id);
                }
                case "importedDelivery" ->
                        f.base.db.update(
                                "UPDATE agent_review_delivery SET import_id='history' WHERE"
                                        + " operation_id=?",
                                op);
                case "importedEvent" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET import_id='history' WHERE"
                                        + " event_id=?",
                                id);
                default -> throw new AssertionError(attack);
            }
            assertEquals(
                    List.of(), object(status(f.detail(id)).get("reconciliation")).get("states"));
            assertTrue(f.list(filter("reconciliation", "PENDING"), 100).isEmpty());
            assertTrue(
                    f.reviews
                            .list(
                                    f.caller,
                                    REPO,
                                    Long.MAX_VALUE,
                                    100,
                                    filter("reconciliation", "PENDING"))
                            .isEmpty());
        }
    }

    @Test
    void importedPreparationAndPurgedHistoryStayIsolated() throws Exception {
        try (var f = new Fixture()) {
            String id = f.event(1);
            f.prep(id, "HELD", SECRET);
            f.state(id, "PREPARATION_HELD", "");
            f.base.db.update(
                    "UPDATE agent_review_event SET import_id='history' WHERE event_id=?", id);
            assertTrue(object(status(f.detail(id)).get("preparation")).isEmpty());
            assertTrue(f.list(filter("preparation", "HELD"), 100).isEmpty());
            f.base.db.update(
                    "INSERT INTO agent_review_import"
                            + " VALUES('history',?,'source','hash','PURGED','{}',1,1)",
                    f.scope);
            assertTrue(f.list(ReviewReadOnlyStatus.Filters.none(), 100).isEmpty());
            assertTrue(f.reviews.list(f.caller, REPO).isEmpty());
            assertEquals(
                    410, assertThrows(ApiProblem.class, () -> f.console.view(f.scope, id)).status);
        }
    }

    @Test
    void enrichmentQueryCountIsBoundedIndependentlyOfPageSize() throws Exception {
        try (var f = new Fixture()) {
            for (int i = 0; i < 12; i++) f.event(100 + i);
            var db = spy(f.base.db);
            var store =
                    new ReviewStore(
                            db,
                            f.tx,
                            f.access,
                            ApiPlatformTest.JSON,
                            (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"));
            var console =
                    new ReviewConsole(
                            store,
                            (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"));
            for (int limit : List.of(1, 12)) {
                clearInvocations(db);
                assertEquals(
                        limit, items(console.list(f.scope, REPO, Long.MAX_VALUE, limit)).size());
                var sql = org.mockito.ArgumentCaptor.forClass(String.class);
                verify(db, times(4)).queryForList(sql.capture(), any(Object[].class));
                assertTrue(
                        sql.getAllValues().stream()
                                .allMatch(
                                        q -> q.startsWith("SELECT ") && !q.contains("FOR UPDATE")));
            }
        }
    }

    @Test
    void unscopedLegacyTaskUsesOnlyTheEmptyBusinessBoundary() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String id = f.event(1), task = f.dispatchReview(id), op = UUID.randomUUID().toString();
            f.base.db.update(
                    "INSERT INTO agent_delivery_tool_call VALUES(?,?,?,?,?,'UNKNOWN',NULL,1,1)",
                    op,
                    task,
                    op,
                    "hash",
                    "{}");
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,operation_id,updated_at)"
                        + " SELECT"
                        + " ?,scope_key,repository,item_number,event_id,head_sha,'COMMENT','',1,'UNKNOWN',?,1"
                        + " FROM agent_review_event WHERE event_id=?",
                    UUID.randomUUID().toString(),
                    op,
                    id);
            f.base.db.update(
                    "INSERT INTO agent_delivery_reconciliation"
                        + " VALUES(?,'alpha','github_review_submit','PENDING',0,3,1,NULL,NULL,NULL,0,1,1)",
                    op);
            assertEquals(
                    List.of("PENDING"),
                    object(status(f.reviews.view(f.caller, id)).get("reconciliation"))
                            .get("states"));
            f.base.db.update(
                    "UPDATE agent_review_repository SET"
                        + " business_tenant='foreign',business_subject='foreign' WHERE scope_key=?",
                    ReviewStore.scope(f.caller));
            assertEquals(
                    List.of(),
                    object(status(f.reviews.view(f.caller, id)).get("reconciliation"))
                            .get("states"));
        }
    }

    @Test
    void safeFailureReasonsExplainCodesWithoutReadingFreeFormReasons() throws Exception {
        try (var f = new Fixture()) {
            var cases =
                    Map.of(
                            "REVIEW_CONTEXT_BUDGET_EXCEEDED",
                            "超过安全预算",
                            "REVIEW_SOURCE_FETCH_TIMEOUT",
                            "读取暂时不可用",
                            "REVIEW_SOURCE_PATH_UNSAFE",
                            "未通过安全校验",
                            SECRET,
                            "暂无可公开的失败原因说明");
            int number = 0;
            for (var example : cases.entrySet()) {
                String id = f.event(++number);
                f.prep(id, "HELD", example.getKey());
                f.state(id, "PREPARATION_HELD", "PREPARATION_NEEDS_ATTENTION");
                var preparation = object(status(f.detail(id)).get("preparation"));
                assertTrue(preparation.get("summary").toString().contains(example.getValue()));
                assertFalse(preparation.toString().contains(SECRET));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "pending",
                " PENDING",
                "PENDING ",
                "PENDING\n",
                "PENDING' OR 1=1--",
                "UNKNOWN_CODE"
            })
    void everyFilterRejectsIllegalValuesWithoutNormalizing(String bad) {
        for (String kind : List.of("state", "supersession", "preparation", "reconciliation"))
            assertEquals(400, assertThrows(ApiProblem.class, () -> filter(kind, bad)).status);
    }
}
