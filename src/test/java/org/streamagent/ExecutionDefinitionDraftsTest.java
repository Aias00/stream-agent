package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.security.TenantGovernance;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ExecutionDefinitionDraftsTest {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            ExecutionDefinitionsTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final class Fixture extends ExecutionDefinitionsTest.Fixture {
        final ExecutionDefinitionDrafts drafts;

        Fixture(String backend) throws Exception {
            super(backend);
            drafts =
                    new ExecutionDefinitionDrafts(
                            base.db,
                            definitions,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            JSON,
                            new AdminAudit(base.db, JSON));
        }

        JsonNode body(String id) {
            return JSON.valueToTree(single(id));
        }

        String create(String capability) {
            String id = UUID.randomUUID().toString();
            drafts.save(id, 0, body(capability), "admin");
            return id;
        }

        long count(String table) {
            return base.db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        }

        long auditCount() {
            return count("agent_admin_audit");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void incompleteDraftCrudUsesCasCopiesInputAndPublishesOnlyAfterStrictPreflight(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String id = UUID.randomUUID().toString();
            var input = JSON.createObjectNode().put("unfinished", "PRIVATE_DRAFT");
            var created = f.drafts.save(id, 0, input, "admin");
            assertEquals(1, created.revision());
            assertEquals("DRAFT", created.status());
            assertNull(created.publishedDefinitionHash());
            input.put("unfinished", "mutated");
            ((ObjectNode) created.publication()).put("unfinished", "mutated");
            assertEquals(
                    "PRIVATE_DRAFT", f.drafts.view(id).publication().path("unfinished").asText());
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.save(id, 0, f.body("answer"), "admin"))
                            .code);
            long audit = f.auditCount();
            assertThrows(ApiProblem.class, () -> f.drafts.preflight(id, 1));
            assertEquals(audit, f.auditCount());
            assertEquals(0, f.count("agent_execution_definition"));
            assertEquals(created, f.drafts.view(id));
            var saved = f.drafts.save(id, 1, f.body("answer"), "admin");
            assertEquals(2, saved.revision());
            var check = f.drafts.preflight(id, 2);
            assertEquals(id, check.draftId());
            assertEquals("answer", check.capabilityId());
            assertEquals("1", check.version());
            assertEquals(ExecutionDefinitions.Mode.SINGLE_AGENT, check.mode());
            var published = f.drafts.publish(id, 2, check.definitionHash(), "admin");
            assertEquals(3, published.revision());
            assertEquals("PUBLISHED", published.status());
            assertEquals(check.definitionHash(), published.publishedDefinitionHash());
            assertEquals(
                    check.definitionHash(),
                    f.definitions.definition("answer", "1", true).definitionHash());
            long committedAudit = f.auditCount();
            assertEquals(published, f.drafts.publish(id, 2, check.definitionHash(), "retry"));
            assertEquals(committedAudit, f.auditCount());
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.publish(id, 1, check.definitionHash(), "admin"))
                            .code);
            assertEquals(
                    "EXECUTION_PREFLIGHT_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.publish(id, 2, "0".repeat(64), "admin"))
                            .code);
            assertEquals(
                    "EXECUTION_DRAFT_NOT_EDITABLE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.save(id, 3, f.body("answer"), "admin"))
                            .code);
            assertEquals(
                    "EXECUTION_DRAFT_NOT_EDITABLE",
                    assertThrows(ApiProblem.class, () -> f.drafts.archive(id, 3, "admin")).code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void preflightAndPrepareNeverWriteAndRejectExistingVersionsOrInvalidCompleteContracts(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String id = f.create("answer");
            long audit = f.auditCount();
            var prepared = f.definitions.prepare(f.single("answer"));
            var check = f.drafts.preflight(id, 1);
            assertEquals(prepared.definitionHash(), check.definitionHash());
            assertEquals(audit, f.auditCount());
            assertEquals(0, f.count("agent_execution_definition"));
            assertEquals(1, f.drafts.view(id).revision());
            assertEquals(
                    "EXECUTION_PREFLIGHT_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.publish(id, 1, "0".repeat(64), "admin"))
                            .code);
            assertEquals(audit, f.auditCount());
            assertEquals(0, f.count("agent_execution_definition"));
            f.definitions.register(f.single("answer"));
            audit = f.auditCount();
            assertEquals(
                    "EXECUTION_VERSION_EXISTS",
                    assertThrows(ApiProblem.class, () -> f.drafts.preflight(id, 1)).code);
            assertEquals(audit, f.auditCount());
            assertEquals(
                    "EXECUTION_VERSION_EXISTS",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.publish(id, 1, check.definitionHash(), "admin"))
                            .code);
            assertEquals("DRAFT", f.drafts.view(id).status());
            var invalid = (ObjectNode) f.body("invalid");
            ((ObjectNode) invalid.path("limits")).put("maxTokens", 1);
            String other = UUID.randomUUID().toString();
            f.drafts.save(other, 0, invalid, "admin");
            long before = f.auditCount();
            assertEquals(
                    "EXECUTION_TOKEN_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.drafts.preflight(other, 1)).code);
            assertEquals(before, f.auditCount());
            assertEquals(1, f.count("agent_execution_definition"));
            invalid.put("unknown", "unfinished field");
            f.drafts.save(other, 1, invalid, "admin");
            assertEquals(
                    "INVALID_EXECUTION_DEFINITION",
                    assertThrows(ApiProblem.class, () -> f.drafts.preflight(other, 2)).code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicationRechecksCurrentRevisionAndLeafAvailabilityWithoutCommittingPartialState(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String id = f.create("answer");
            var check = f.drafts.preflight(id, 1);
            var changed = (ObjectNode) f.body("answer");
            changed.put("version", "2");
            f.drafts.save(id, 1, changed, "admin");
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.publish(id, 1, check.definitionHash(), "admin"))
                            .code);
            assertEquals(
                    "EXECUTION_PREFLIGHT_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.drafts.publish(id, 2, check.definitionHash(), "admin"))
                            .code);
            var current = f.drafts.preflight(id, 2);
            f.access.enableCapability("generate.text", "1", false, "admin");
            long audit = f.auditCount();
            assertThrows(
                    ApiProblem.class,
                    () -> f.drafts.publish(id, 2, current.definitionHash(), "admin"));
            assertEquals(0, f.count("agent_execution_definition"));
            assertEquals(2, f.drafts.view(id).revision());
            assertEquals(audit, f.auditCount());
            f.access.enableCapability("generate.text", "1", true, "admin");
            assertEquals(
                    "PUBLISHED",
                    f.drafts.publish(id, 2, current.definitionHash(), "admin").status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void savePublishAndArchiveJoinOuterRollbackIncludingTheirAudit(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String id = f.create("answer");
            var initial = f.drafts.view(id);
            var check = f.drafts.preflight(id, 1);
            long audit = f.auditCount();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.drafts.publish(id, 1, check.definitionHash(), "admin");
                                        throw new IllegalStateException("rollback publish");
                                    }));
            assertEquals(initial, f.drafts.view(id));
            assertEquals(0, f.count("agent_execution_definition"));
            assertEquals(audit, f.auditCount());
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.drafts.save(id, 1, JSON.createObjectNode(), "admin");
                                        throw new IllegalStateException("rollback save");
                                    }));
            assertEquals(initial, f.drafts.view(id));
            assertEquals(audit, f.auditCount());
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.drafts.archive(id, 1, "admin");
                                        throw new IllegalStateException("rollback archive");
                                    }));
            assertEquals(initial, f.drafts.view(id));
            assertEquals(audit, f.auditCount());
            String failed = UUID.randomUUID().toString();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.drafts.save(failed, 0, f.body("bad-actor"), null));
            assertEquals(404, assertThrows(ApiProblem.class, () -> f.drafts.view(failed)).status);
            var archived = f.drafts.archive(id, 1, "admin");
            assertEquals("ARCHIVED", archived.status());
            assertEquals(2, archived.revision());
            assertEquals(
                    "EXECUTION_DRAFT_NOT_EDITABLE",
                    assertThrows(ApiProblem.class, () -> f.drafts.preflight(id, 2)).code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentEditorsHaveOneWinnerAndSamePublicationRetriesHaveOneImmutableVersion(
            String backend) throws Exception {
        try (var f = new Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = f.create("answer");
            var gate = new CountDownLatch(1);
            var editors = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 6; i++)
                editors.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        f.drafts.save(id, 1, f.body("answer"), "editor");
                                        return true;
                                    } catch (ApiProblem conflict) {
                                        assertEquals("REVISION_CONFLICT", conflict.code);
                                        return false;
                                    }
                                }));
            gate.countDown();
            int winners = 0;
            for (var result : editors) if (result.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertEquals(2, f.drafts.view(id).revision());
            var check = f.drafts.preflight(id, 2);
            var publishes = new ArrayList<Future<ExecutionDefinitionDrafts.Draft>>();
            for (int i = 0; i < 6; i++)
                publishes.add(
                        pool.submit(
                                () ->
                                        f.drafts.publish(
                                                id, 2, check.definitionHash(), "publisher")));
            for (var result : publishes) {
                var published = result.get(10, TimeUnit.SECONDS);
                assertEquals(3, published.revision());
                assertEquals("PUBLISHED", published.status());
            }
            assertEquals(1, f.count("agent_execution_definition"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='execution_draft_published'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void twoDraftsCannotPublishTheSameVersionAndFailedPublicationRemainsEditable(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String first = f.create("answer"), second = f.create("answer");
            String hash = f.drafts.preflight(first, 1).definitionHash();
            assertEquals(hash, f.drafts.preflight(second, 1).definitionHash());
            var gate = new CountDownLatch(1);
            var results = new ArrayList<Future<Boolean>>();
            for (String id : List.of(first, second))
                results.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        f.drafts.publish(id, 1, hash, "admin");
                                        return true;
                                    } catch (ApiProblem conflict) {
                                        assertEquals("EXECUTION_VERSION_EXISTS", conflict.code);
                                        return false;
                                    }
                                }));
            gate.countDown();
            int success = 0;
            for (var result : results) if (result.get(10, TimeUnit.SECONDS)) success++;
            assertEquals(1, success);
            assertEquals(1, f.count("agent_execution_definition"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition_draft WHERE"
                                    + " status='DRAFT' AND revision=1",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void theGlobalDraftLimitIsSerializedAndArchivingReturnsCapacity(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < 255; i++) rows.add(new Object[] {UUID.randomUUID().toString()});
            f.base.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_execution_definition_draft(draft_id,revision,status,publication_json,created_at,updated_at)"
                        + " VALUES(?,1,'DRAFT','{}',1,1)",
                    rows);
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<String>>();
            for (int i = 0; i < 2; i++)
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    String id = UUID.randomUUID().toString();
                                    try {
                                        f.drafts.save(id, 0, JSON.createObjectNode(), "admin");
                                        return id;
                                    } catch (ApiProblem limited) {
                                        assertEquals("EXECUTION_DRAFT_LIMITED", limited.code);
                                        return null;
                                    }
                                }));
            gate.countDown();
            var winners = new ArrayList<String>();
            for (var attempt : attempts) {
                var id = attempt.get(10, TimeUnit.SECONDS);
                if (id != null) winners.add(id);
            }
            assertEquals(1, winners.size());
            assertEquals(256, f.count("agent_execution_definition_draft"));
            f.drafts.archive(winners.getFirst(), 1, "admin");
            f.drafts.save(UUID.randomUUID().toString(), 0, JSON.createObjectNode(), "admin");
            assertEquals(
                    256,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition_draft WHERE"
                                    + " status='DRAFT'",
                            Integer.class));
        }
    }

    @Test
    void draftIdentityRevisionPaginationAndReturnedSummaryAreStrictAndBounded() throws Exception {
        try (var f = new Fixture("h2")) {
            String id = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
            for (String invalid :
                    List.of(id.toUpperCase(Locale.ROOT), "1-1-1-1-1", id + " ", "not-a-uuid"))
                assertEquals(
                        "INVALID_EXECUTION_DRAFT",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.drafts.save(
                                                        invalid,
                                                        0,
                                                        JSON.createObjectNode(),
                                                        "admin"))
                                .code);
            for (long invalid : List.of(-1L, 9007199254740991L, Long.MAX_VALUE))
                assertThrows(
                        ApiProblem.class,
                        () -> f.drafts.save(id, invalid, JSON.createObjectNode(), "admin"));
            assertEquals(404, assertThrows(ApiProblem.class, () -> f.drafts.view(id)).status);
            for (int i = 1; i <= 3; i++)
                f.drafts.save(
                        String.format("00000000-0000-0000-0000-%012d", i),
                        0,
                        JSON.createObjectNode().put("private", "PRIVATE_DRAFT"),
                        "admin");
            var page = f.drafts.page(2, null);
            assertEquals(2, page.items().size());
            assertNotNull(page.nextCursor());
            assertFalse(JSON.writeValueAsString(page).contains("PRIVATE_DRAFT"));
            assertFalse(page.items().getFirst().containsKey("publication"));
            var last = f.drafts.page(2, page.nextCursor());
            assertEquals(1, last.items().size());
            assertNull(last.nextCursor());
            assertThrows(ApiProblem.class, () -> f.drafts.page(101, null));
            assertThrows(ApiProblem.class, () -> f.drafts.page(0, null));
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.drafts.page(
                                                    1,
                                                    CatalogPage.cursor(
                                                            "execution-definitions", "one", "1")))
                            .code);
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.drafts.page(
                                                    1,
                                                    CatalogPage.cursor(
                                                            "execution-definition-drafts",
                                                            id.toUpperCase(Locale.ROOT))))
                            .code);
        }
    }

    @Test
    void draftsAcceptIncompleteJsonAtTheByteAndDepthLimitsButRejectOversizeOrNonJsonValues()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var size = JSON.createObjectNode().put("text", "");
            int overhead = JSON.writeValueAsBytes(size).length;
            size.put("text", "x".repeat(131072 - overhead));
            f.drafts.save(UUID.randomUUID().toString(), 0, size, "admin");
            size.put("text", size.path("text").asText() + "x");
            assertThrows(
                    ApiProblem.class,
                    () -> f.drafts.save(UUID.randomUUID().toString(), 0, size, "admin"));
            var depth = JSON.createObjectNode();
            var current = depth;
            for (int i = 0; i < 23; i++) current = current.putObject("nested");
            current.put("value", true);
            f.drafts.save(UUID.randomUUID().toString(), 0, depth, "admin");
            current.remove("value");
            current.putObject("extra").put("value", true);
            assertThrows(
                    ApiProblem.class,
                    () -> f.drafts.save(UUID.randomUUID().toString(), 0, depth, "admin"));
            for (JsonNode invalid :
                    List.of(
                            JSON.createArrayNode(),
                            JSON.getNodeFactory().nullNode(),
                            JSON.createObjectNode().put("value", Double.NaN),
                            JSON.createObjectNode().put("text", "界".repeat(44000))))
                assertThrows(
                        ApiProblem.class,
                        () -> f.drafts.save(UUID.randomUUID().toString(), 0, invalid, "admin"));
            var large =
                    f.drafts.save(
                            UUID.randomUUID().toString(),
                            0,
                            JSON.createObjectNode()
                                    .put("unfinishedNumber", new BigDecimal("1e1000")),
                            "admin");
            assertEquals(
                    0,
                    new BigDecimal("1e1000")
                            .compareTo(
                                    f.drafts
                                            .view(large.id())
                                            .publication()
                                            .path("unfinishedNumber")
                                            .decimalValue()));
        }
    }

    @Test
    void diffShowsOnlyBoundedPointerChangesAndCanonicalHashesWithoutFrozenPromptsOrDraftValues()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var published = f.definitions.register(f.workflow("answer"));
            var body = (ObjectNode) JSON.valueToTree(published.publication());
            body.put("a/b~c", "PRIVATE_DRAFT");
            body.remove("single");
            ((ObjectNode) body.path("limits")).put("maxSteps", 2);
            ((com.fasterxml.jackson.databind.node.ArrayNode)
                            body.path("workflow").path("inputBindings"))
                    .add(JSON.createObjectNode().put("inputKey", "PRIVATE_VALUE"));
            String id = UUID.randomUUID().toString();
            f.drafts.save(id, 0, body, "admin");
            long audit = f.auditCount();
            var diff = JSON.valueToTree(f.drafts.diff(id, "1"));
            assertEquals(audit, f.auditCount());
            var changes = new HashMap<String, JsonNode>();
            diff.path("changes")
                    .forEach(change -> changes.put(change.path("path").asText(), change));
            assertEquals("add", changes.get("/a~1b~0c").path("kind").asText());
            assertEquals(
                    ApiAccess.hash("\"PRIVATE_DRAFT\""),
                    changes.get("/a~1b~0c").path("afterHash").asText());
            assertTrue(changes.get("/a~1b~0c").path("beforeHash").isNull());
            assertEquals("remove", changes.get("/single").path("kind").asText());
            assertTrue(changes.get("/single").path("afterHash").isNull());
            assertEquals("replace", changes.get("/workflow/inputBindings").path("kind").asText());
            assertFalse(
                    changes.keySet().stream()
                            .anyMatch(path -> path.startsWith("/workflow/inputBindings/")));
            assertFalse(diff.path("truncated").asBoolean());
            String publicDiff = diff.toString();
            for (String forbidden :
                    List.of(
                            "PRIVATE_DRAFT",
                            "PRIVATE_VALUE",
                            "systemPrompt",
                            "Return a JSON object")) assertFalse(publicDiff.contains(forbidden));
            var normalized = (ObjectNode) JSON.valueToTree(published.publication());
            ((ObjectNode) normalized.path("limits")).put("maxTokens", new BigDecimal("64000.00"));
            f.drafts.save(id, 1, normalized, "admin");
            assertTrue(((List<?>) f.drafts.diff(id, "1").get("changes")).isEmpty());
            for (int i = 0; i < 150; i++) normalized.put("added" + i, "PRIVATE_DRAFT");
            f.drafts.save(id, 2, normalized, "admin");
            var limited = f.drafts.diff(id, "1");
            assertEquals(128, ((List<?>) limited.get("changes")).size());
            assertEquals(true, limited.get("truncated"));
            assertEquals(
                    published.definitionHash(),
                    f.definitions.definition("answer", "1", true).definitionHash());
            String audits =
                    f.base.db
                            .queryForList(
                                    "SELECT details_json FROM agent_admin_audit", String.class)
                            .toString();
            assertFalse(audits.contains("PRIVATE_DRAFT"));
            assertFalse(audits.contains("PRIVATE_VALUE"));
            assertFalse(audits.contains("Return a JSON object"));
            var complete = (ObjectNode) JSON.valueToTree(published.publication());
            complete.remove(List.of("single", "multiAgent"));
            String sparse = UUID.randomUUID().toString();
            f.drafts.save(sparse, 0, complete, "admin");
            assertTrue(
                    ((List<?>) f.drafts.diff(sparse, "1").get("changes")).isEmpty(),
                    "omitted null mode fields normalize to the typed publication");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void allThreeModesUseTheSamePrepareAndPublishContract(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            for (var publication :
                    List.of(f.single("single"), f.workflow("workflow"), f.multi("team"))) {
                String id = UUID.randomUUID().toString();
                f.drafts.save(id, 0, JSON.valueToTree(publication), "admin");
                var check = f.drafts.preflight(id, 1);
                assertEquals(publication.mode(), check.mode());
                assertEquals(
                        f.definitions.prepare(publication).definitionHash(),
                        check.definitionHash());
                f.drafts.publish(id, 1, check.definitionHash(), "admin");
                assertEquals(
                        check.definitionHash(),
                        f.definitions
                                .definition(publication.id(), publication.version(), true)
                                .definitionHash());
            }
            assertEquals(3, f.count("agent_execution_definition"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void decimalSchemasPreserveLegacyFrozenHashesThroughDraftPreflightPublicationAndReload(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var schema =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"number\",\"minimum\":0.1,\"enum\":[0.1,1.0,10000000.0]}},\"required\":[\"value\"],\"additionalProperties\":false}");
            var ref = new ExecutionDefinitions.CapabilityRef("numeric", "1");
            f.access.register(
                    new ApiAccess.Capability(
                            ref.id(), ref.version(), "generate", schema, schema, 120),
                    "admin");
            var limits = new ExecutionDefinitions.Limits(64000, 120, 1, 1);
            var single =
                    new ExecutionDefinitions.Publication(
                            "decimal-single",
                            "1",
                            ExecutionDefinitions.Mode.SINGLE_AGENT,
                            schema,
                            schema,
                            limits,
                            new ExecutionDefinitions.Single(ref),
                            null,
                            null);
            var plan =
                    new WorkflowPlan(
                            List.of(
                                    new WorkflowPlan.Node(
                                            "answer",
                                            ref.id(),
                                            ref.version(),
                                            JSON.createObjectNode().put("value", 0.1),
                                            List.of(),
                                            List.of())),
                            "answer",
                            1,
                            64000,
                            120,
                            JSON.createObjectNode());
            var workflow =
                    new ExecutionDefinitions.Publication(
                            "decimal-workflow",
                            "1",
                            ExecutionDefinitions.Mode.WORKFLOW,
                            schema,
                            schema,
                            limits,
                            null,
                            new ExecutionDefinitions.Workflow(plan, List.of()),
                            null);
            f.leafGrants(Set.of("numeric@1"));
            for (var publication : List.of(single, workflow)) {
                var legacy = f.definitions.prepare(publication);
                String legacyJson = JSON.writeValueAsString(legacy),
                        id = UUID.randomUUID().toString();
                f.drafts.save(id, 0, JSON.valueToTree(publication), "admin");
                assertTrue(
                        f.drafts
                                .view(id)
                                .publication()
                                .path("inputSchema")
                                .path("properties")
                                .path("value")
                                .path("minimum")
                                .isBigDecimal());
                var check = f.drafts.preflight(id, 1);
                assertEquals(legacy.definitionHash(), check.definitionHash());
                f.drafts.publish(id, 1, check.definitionHash(), "admin");
                var reloaded =
                        f.definitions.definition(publication.id(), publication.version(), true);
                assertEquals(legacy, reloaded);
                assertEquals(legacyJson, JSON.writeValueAsString(reloaded));
                assertEquals(
                        legacyJson,
                        f.base.db.queryForObject(
                                "SELECT definition_json FROM agent_execution_definition WHERE"
                                        + " definition_id=? AND version='1'",
                                String.class,
                                publication.id()));
                f.grant(publication.id() + "@1");
                assertEquals(
                        reloaded,
                        f.definitions.requireAuthorized(f.current(), publication.id(), "1"));
            }
        }
    }

    @Test
    void diffBoundsLongPointersAndTotalEncodedBytesWithoutReturningFalsePointerPrefixes()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var original = f.workflow("large-diff");
            var input = (ObjectNode) original.inputSchema();
            String shared = "p".repeat(3000);
            var entries =
                    ((ObjectNode) input.path("properties"))
                            .putObject(shared)
                            .put("type", "object")
                            .putObject("properties");
            for (int i = 0; i < 128; i++)
                entries.putObject("field" + i).put("type", "string").put("title", "before");
            var base =
                    new ExecutionDefinitions.Publication(
                            original.id(),
                            original.version(),
                            original.mode(),
                            input,
                            original.resultSchema(),
                            original.limits(),
                            null,
                            original.workflow(),
                            null);
            f.definitions.register(base);
            var changed = (ObjectNode) JSON.valueToTree(base);
            changed.path("inputSchema")
                    .path("properties")
                    .path(shared)
                    .path("properties")
                    .forEach(value -> ((ObjectNode) value).put("title", "after"));
            String id = UUID.randomUUID().toString();
            f.drafts.save(id, 0, changed, "admin");
            var bounded = f.drafts.diff(id, "1");
            assertEquals(true, bounded.get("truncated"));
            var changes = (List<?>) bounded.get("changes");
            assertFalse(changes.isEmpty());
            assertTrue(changes.size() < 128);
            assertTrue(JSON.writeValueAsBytes(bounded).length <= 131072);
            String oversized = "q".repeat(5000);
            var longKey = (ObjectNode) JSON.valueToTree(base);
            longKey.put(oversized, "private");
            f.drafts.save(id, 1, longKey, "admin");
            var skipped = f.drafts.diff(id, "1");
            assertEquals(true, skipped.get("truncated"));
            assertTrue(((List<?>) skipped.get("changes")).isEmpty());
            assertTrue(JSON.writeValueAsBytes(skipped).length <= 131072);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v50UpgradeLeavesHistoricalFrozenDefinitionsAndHashesByteForByteUnchanged(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var historical = f.definitions.prepare(f.single("historical"));
            String encoded = JSON.writeValueAsString(historical);
            var old =
                    Flyway.configure()
                            .dataSource(f.base.db.getDataSource())
                            .cleanDisabled(false)
                            .target("49")
                            .load();
            old.clean();
            old.migrate();
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_execution_definition(definition_id,version,mode,definition_json,definition_hash,enabled,created_at)"
                        + " VALUES('historical','1','SINGLE_AGENT',?,?,TRUE,1)",
                    encoded,
                    historical.definitionHash());
            var upgrade =
                    Flyway.configure().dataSource(f.base.db.getDataSource()).target("50").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(
                    encoded,
                    f.base.db.queryForObject(
                            "SELECT definition_json FROM agent_execution_definition WHERE"
                                    + " definition_id='historical'",
                            String.class));
            assertEquals(
                    historical.definitionHash(),
                    f.definitions.definition("historical", "1", true).definitionHash());
            for (String table :
                    List.of(
                            "agent_execution_definition_draft",
                            "agent_execution_binding",
                            "agent_execution_binding_history")) assertEquals(0, f.count(table));
        }
    }
}
