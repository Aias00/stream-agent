package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

/** Real transactions on both supported databases, including business scope and live revocation. */
class ApplicationKnowledgeStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final class Fixture extends ApiPlatformTest.Fixture {
        final TenantGovernance governance;
        final ApplicationKnowledge knowledge;
        final ApplicationTenants tenants;
        final ApiAccess.Issued credential;

        Fixture(String backend) throws Exception {
            super(backend);
            client("alpha");
            credential = key("alpha");
            governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            var audit = new AdminAudit(base.db, ApiPlatformTest.JSON);
            knowledge =
                    new ApplicationKnowledge(
                            base.db, access, base.store, governance, ApiPlatformTest.JSON, audit);
            tenants = new ApplicationTenants(base.db, governance, audit);
            var beans = new StaticListableBeanFactory();
            beans.addBean("knowledge", knowledge);
            beans.addBean("tenants", tenants);
            ReflectionTestUtils.setField(
                    access,
                    "applicationKnowledge",
                    beans.getBeanProvider(ApplicationKnowledge.class));
            ReflectionTestUtils.setField(
                    access, "applicationTenants", beans.getBeanProvider(ApplicationTenants.class));
            ReflectionTestUtils.setField(
                    governance,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            var defaults = tenants.get("alpha");
            tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            true,
                            false,
                            0,
                            defaults.tenant(),
                            defaults.subject(),
                            1024,
                            1024),
                    "test");
        }

        ApplicationKnowledge.Library library(String id, String scope) {
            return knowledge.saveLibrary(
                    "alpha",
                    new ApplicationKnowledge.Library(id, 0, id, true, scope, Set.of("generate")),
                    "test");
        }

        ApplicationKnowledge.Library library(String id) {
            return knowledge.libraries("alpha").stream()
                    .filter(l -> l.id().equals(id))
                    .findFirst()
                    .orElseThrow();
        }

        Map<String, Object> ingest(String id, String text, String tenant, String subject) {
            return knowledge.ingest(
                    "alpha",
                    id,
                    library(id).revision(),
                    new ApplicationKnowledge.DocumentInput(
                            "Fixture", "fixture", text, tenant, subject),
                    "test");
        }

        ApplicationKnowledge.Profile profile(String id, long revision, String... libraries) {
            return knowledge.publishProfile(
                    new ApplicationKnowledge.Profile(
                            id,
                            revision,
                            "alpha",
                            List.of(libraries),
                            "bm25",
                            10,
                            8000,
                            0,
                            0,
                            0,
                            10),
                    "test");
        }

        void publish(String version, ApplicationKnowledge.Profile profile) {
            var original = access.definition("generate.text", "1", true).capability();
            access.register(
                    new ApiAccess.Capability(
                            original.id(),
                            version,
                            original.agentId(),
                            original.inputSchema(),
                            original.resultSchema(),
                            120,
                            null,
                            null,
                            profile.ref()),
                    "test");
            var client = access.client("alpha");
            var grants = new HashSet<>(client.grants());
            grants.add("generate.text@" + version);
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            grants,
                            client.scopes(),
                            client.maxPending(),
                            client.maxRunning(),
                            client.requestsPerMinute(),
                            client.dailyTokens(),
                            client.maxTaskSeconds()),
                    "test");
        }

        ApiAccess.Principal caller(String tenant, String subject) {
            return access.authenticate(credential.apiKey(), "tasks:create", tenant, subject);
        }

        String submit(ApiAccess.Principal caller, String version, String query) {
            return (String)
                    tasks.submit(
                                    caller,
                                    UUID.randomUUID().toString(),
                                    new ApiTasks.Request(
                                            "generate.text",
                                            version,
                                            ApiPlatformTest.JSON.valueToTree(Map.of("text", query)),
                                            ApiPlatformTest.JSON.createObjectNode()))
                            .get("id");
        }

        DurableStore.Run run(String task) {
            return base.store.run(
                    base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task));
        }

        DurableStore.Run claim(String task) {
            var run = base.store.claim(run(task).id(), "knowledge-test", 60000);
            assertNotNull(run);
            return run;
        }

        ApplicationKnowledge.Retrieval retrieve(
                ApiAccess.Principal caller, String version, String query) {
            var run = claim(submit(caller, version, query));
            var result = knowledge.retrieveForRun(run, query, true, 10, 8000);
            base.store.complete(run, "{\"answer\":\"ok\"}");
            return result;
        }
    }

    private static Set<String> texts(ApplicationKnowledge.Retrieval result) {
        return new HashSet<>(result.hits().stream().map(hit -> hit.text()).toList());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void applicationTenantAndSubjectLibrariesFilterBeforeRankingWithCaseSensitiveScope(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            f.library("public", "APPLICATION");
            f.library("family", "TENANT");
            f.library("personal", "SUBJECT");
            f.ingest("public", "apple PUBLIC", "", "");
            f.ingest("family", "apple FAMILY_UPPER", "family:A", "");
            f.ingest("family", "apple FAMILY_LOWER", "family:a", "");
            f.ingest("personal", "apple ALICE_UPPER", "family:A", "Alice");
            f.ingest("personal", "apple ALICE_LOWER", "family:A", "alice");
            f.ingest("personal", "apple BOB", "family:A", "Bob");
            var profile = f.profile("menu", 1, "public", "family", "personal");
            f.publish("rag", profile);
            assertEquals(
                    Set.of("apple PUBLIC", "apple FAMILY_UPPER", "apple ALICE_UPPER"),
                    texts(f.retrieve(f.caller("family:A", "Alice"), "rag", "apple")));
            assertEquals(
                    Set.of("apple PUBLIC", "apple FAMILY_UPPER", "apple ALICE_LOWER"),
                    texts(f.retrieve(f.caller("family:A", "alice"), "rag", "apple")));
            assertEquals(
                    Set.of("apple PUBLIC", "apple FAMILY_LOWER"),
                    texts(f.retrieve(f.caller("family:a", "Alice"), "rag", "apple")));
            assertEquals(
                    "KNOWLEDGE_BUSINESS_SCOPE_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.submit(f.caller("", ""), "rag", "apple"))
                            .code);
            f.client("beta");
            assertEquals(
                    "KNOWLEDGE_ACCESS_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.knowledge.requireAuthorized(
                                                    new ApiAccess.Principal(
                                                            "beta",
                                                            "",
                                                            Set.of(),
                                                            "family:A",
                                                            "Alice"),
                                                    "generate",
                                                    profile))
                            .code);
            var result = f.retrieve(f.caller("family:A", "Bob"), "rag", "apple");
            String audit = f.access.encode(result.provenance());
            assertFalse(audit.contains("apple BOB"));
            assertTrue(audit.contains("chunk_libraries"));
            assertTrue(
                    result.hits().stream()
                            .allMatch(
                                    hit ->
                                            hit.document_revision() == 1
                                                    && hit.index_version()
                                                            .startsWith("application-bm25-v1:")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void retryDeduplicationIncludesMetadataAndDeletionAllowsExplicitFreshImport(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var library = f.library("library", "APPLICATION");
            var input =
                    new ApplicationKnowledge.DocumentInput(
                            "First", "source", "apple unchanged", "", "");
            var first = f.knowledge.ingest("alpha", "library", library.revision(), input, "test");
            assertEquals(
                    first,
                    f.knowledge.ingest("alpha", "library", library.revision(), input, "test"));
            var changed =
                    new ApplicationKnowledge.DocumentInput(
                            "Different title", "source", "apple unchanged", "", "");
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.knowledge.ingest(
                                                    "alpha",
                                                    "library",
                                                    library.revision(),
                                                    changed,
                                                    "test"))
                            .status);
            var second =
                    f.knowledge.ingest(
                            "alpha", "library", f.library("library").revision(), changed, "test");
            assertNotEquals(first.get("document_id"), second.get("document_id"));
            assertEquals(first.get("sha256"), second.get("sha256"));
            long beforeDelete = f.library("library").revision();
            var deleted =
                    f.knowledge.deleteDocument(
                            "alpha",
                            "library",
                            (String) first.get("document_id"),
                            beforeDelete,
                            "test");
            assertEquals(true, deleted.get("deleted"));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.knowledge.ingest(
                                                    "alpha",
                                                    "library",
                                                    beforeDelete,
                                                    input,
                                                    "test"))
                            .status);
            var fresh =
                    f.knowledge.ingest(
                            "alpha", "library", f.library("library").revision(), input, "test");
            assertNotEquals(first.get("document_id"), fresh.get("document_id"));
            assertEquals(false, fresh.get("deleted"));
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT body FROM agent_api_knowledge_document WHERE document_id=?",
                            String.class,
                            first.get("document_id")));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_knowledge_chunk WHERE document_id=?",
                            Integer.class,
                            first.get("document_id")));
            assertEquals(3, f.knowledge.documents("alpha", "library", "", "").size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void immutableProfilesKeepExistingTasksAndDisablingOneVersionFencesOnlyItsRuns(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.library("library", "APPLICATION");
            f.ingest("library", "apple fixture", "", "");
            var first = f.profile("menu", 1, "library");
            f.publish("one", first);
            var caller = f.caller("", "");
            var original = f.claim(f.submit(caller, "one", "apple"));
            var next = f.profile("menu", 2, "library");
            f.publish("two", next);
            String queued = f.submit(caller, "two", "apple");
            assertTrue(f.base.store.active(original));
            assertEquals(first, f.knowledge.freeze(first.ref(), "generate"));
            assertEquals(
                    "RETRIEVAL_PROFILE_VERSION_EXISTS",
                    assertThrows(ApiProblem.class, () -> f.knowledge.publishProfile(first, "test"))
                            .code);
            var tampered =
                    new ApplicationKnowledge.Profile(
                            first.id(),
                            first.revision(),
                            first.clientId(),
                            first.libraries(),
                            "bm25",
                            1,
                            100,
                            0,
                            0,
                            0,
                            1);
            assertEquals(
                    "RETRIEVAL_PROFILE_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.knowledge.requireAuthorized(
                                                    caller, "generate", tampered))
                            .code);
            f.knowledge.setProfileEnabled(first.ref(), false, "test");
            assertEquals("CANCELLED", f.base.store.run(original.id()).status());
            assertEquals("CREATED", f.run(queued).status());
            assertFalse(
                    f.base.store.output(
                            original,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
            f.knowledge.setProfileEnabled(first.ref(), false, "test");
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=(SELECT"
                                    + " task_id FROM agent_api_task WHERE run_id=?) AND"
                                    + " event_type='task.cancelled'",
                            Integer.class,
                            original.id()));
            assertNotNull(f.claim(queued));
            f.knowledge.setProfileEnabled(first.ref(), true, "test");
            assertEquals("CANCELLED", f.base.store.run(original.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void scopedDeletionCancelsOnlyDependentScopeAndNewDocumentsDoNotCancelAcceptedTasks(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            f.library("family", "TENANT");
            var document = f.ingest("family", "apple original", "family:A", "");
            f.ingest("family", "apple lower", "family:a", "");
            var profile = f.profile("menu", 1, "family");
            f.publish("rag", profile);
            var upper = f.claim(f.submit(f.caller("family:A", "Alice"), "rag", "apple"));
            String lowerTask = f.submit(f.caller("family:a", "Alice"), "rag", "apple");
            f.ingest("family", "apple added", "family:A", "");
            assertTrue(f.base.store.active(upper));
            assertEquals(
                    Set.of("apple original", "apple added"),
                    texts(f.knowledge.retrieveForRun(upper, "apple", true, 10, 8000)));
            f.knowledge.deleteDocument(
                    "alpha",
                    "family",
                    (String) document.get("document_id"),
                    f.library("family").revision(),
                    "test");
            assertEquals("CANCELLED", f.base.store.run(upper.id()).status());
            assertEquals("CREATED", f.run(lowerTask).status());
            var lower = f.claim(lowerTask);
            assertEquals(
                    Set.of("apple lower"),
                    texts(f.knowledge.retrieveForRun(lower, "apple", true, 10, 8000)));
            var library = f.library("family");
            assertEquals(
                    "KNOWLEDGE_SCOPE_IMMUTABLE",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.knowledge.saveLibrary(
                                                    "alpha",
                                                    new ApplicationKnowledge.Library(
                                                            library.id(),
                                                            library.revision(),
                                                            library.name(),
                                                            true,
                                                            "SUBJECT",
                                                            library.allowedAgents()),
                                                    "test"))
                            .code);
            f.knowledge.saveLibrary(
                    "alpha",
                    new ApplicationKnowledge.Library(
                            library.id(),
                            library.revision(),
                            library.name(),
                            true,
                            library.scope(),
                            Set.of("other")),
                    "test");
            assertEquals("CANCELLED", f.base.store.run(lower.id()).status());
            assertEquals(
                    "KNOWLEDGE_ACCESS_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.knowledge.freeze(profile.ref(), "generate"))
                            .code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void scopeQuotaAndOptimisticRevisionSerializeConcurrentWritersAndKeepTombstonesBounded(
            String backend) throws Exception {
        try (var f = new Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.library("library", "APPLICATION");
            String first = null;
            for (int i = 0; i < ApplicationKnowledge.MAX_SCOPE_DOCUMENTS - 1; i++) {
                var document = f.ingest("library", "apple " + i, "", "");
                if (i == 0) first = (String) document.get("document_id");
            }
            long revision = f.library("library").revision();
            var barrier = new CountDownLatch(1);
            var futures = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++) {
                String body = "last " + i;
                futures.add(
                        threads.submit(
                                () -> {
                                    barrier.await();
                                    try {
                                        f.knowledge.ingest(
                                                "alpha",
                                                "library",
                                                revision,
                                                new ApplicationKnowledge.DocumentInput(
                                                        "x", "source", body, "", ""),
                                                "test");
                                        return true;
                                    } catch (ApiProblem rejected) {
                                        assertTrue(
                                                Set.of(
                                                                "KNOWLEDGE_REVISION_CONFLICT",
                                                                "KNOWLEDGE_STORAGE_LIMITED")
                                                        .contains(rejected.code));
                                        return false;
                                    }
                                }));
            }
            barrier.countDown();
            int successes = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) successes++;
            assertEquals(1, successes);
            f.knowledge.deleteDocument(
                    "alpha", "library", first, f.library("library").revision(), "test");
            assertEquals(
                    "KNOWLEDGE_STORAGE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.ingest("library", "overflow", "", ""))
                            .code);
            assertEquals(
                    ApplicationKnowledge.MAX_SCOPE_DOCUMENTS,
                    f.knowledge.documents("alpha", "library", "", "").size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rollbackCannotLeavePartialDocumentIndexProfileOrRevision(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var library = f.library("library", "APPLICATION");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.ingest("library", "苹果 😀 ".repeat(200), "", "");
                                        f.profile("menu", 1, "library");
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(library, f.library("library"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_knowledge_document", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_knowledge_chunk", Integer.class));
            assertEquals(List.of(), f.knowledge.profiles("alpha"));
            assertEquals(
                    400,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.ingest(
                                                    "library",
                                                    "invalid tenant scope",
                                                    "family:A",
                                                    ""))
                            .status);
            if (!backend.equals("h2")) {
                var saved =
                        f.knowledge.saveLibrary(
                                "ALPHA",
                                new ApplicationKnowledge.Library(
                                        "second",
                                        0,
                                        "Second",
                                        true,
                                        "APPLICATION",
                                        Set.of("generate")),
                                "test");
                assertEquals("second", saved.id());
                assertEquals(
                        Set.of("alpha"),
                        new HashSet<>(
                                f.base.db.queryForList(
                                        "SELECT DISTINCT client_id FROM"
                                                + " agent_api_knowledge_library",
                                        String.class)));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void bm25IsDeterministicBoundedAndNeverIncludesForeignPrivateEvidence(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.library("library", "SUBJECT");
            f.ingest("library", "苹果营养膳食。".repeat(180), "family:A", "Alice");
            f.ingest("library", "苹果 膳食 第二份依据", "family:A", "Alice");
            f.ingest("library", "苹果 PRIVATE_FOREIGN ".repeat(30), "family:A", "Bob");
            var profile =
                    f.knowledge.publishProfile(
                            new ApplicationKnowledge.Profile(
                                    "menu",
                                    1,
                                    "alpha",
                                    List.of("library"),
                                    "bm25",
                                    3,
                                    25,
                                    0,
                                    0,
                                    0,
                                    1),
                            "test");
            f.publish("rag", profile);
            var run = f.claim(f.submit(f.caller("family:A", "Alice"), "rag", "苹果"));
            var first = f.knowledge.retrieveForRun(run, "苹果", true, 2, 20);
            var second = f.knowledge.retrieveForRun(run, "苹果", true, 2, 20);
            assertEquals(first, second);
            assertTrue(
                    first.hits().stream().mapToInt(hit -> TextTerms.characters(hit.text())).sum()
                            <= 20);
            assertEquals(
                    first.hits().size(),
                    first.hits().stream().map(hit -> hit.document_id()).distinct().count());
            assertFalse(
                    first.hits().stream().anyMatch(hit -> hit.text().contains("PRIVATE_FOREIGN")));
            assertEquals(2, first.provenance().get("top_k"));
            assertEquals(20, first.provenance().get("max_characters"));
            assertEquals(
                    List.of(), f.knowledge.retrieveForRun(run, "unmatchedxyz", true, 2, 20).hits());
            assertEquals(
                    "APPLICATION_RAG_DISABLED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.knowledge.retrieveForRun(run, "苹果", false, 2, 20))
                            .code);
            f.access.revoke("alpha", f.credential.credential().id(), "test");
            assertEquals(first, f.knowledge.retrieveForRun(run, "苹果", true, 2, 20));
            f.base.db.update(
                    "DELETE FROM agent_api_task_knowledge WHERE session_id=?", run.sessionId());
            assertFalse(f.base.store.active(run));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void deleteAndRetrievalRaceLeavesNoWritableRunAfterRevocationCommits(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.library("library", "APPLICATION");
            var document = f.ingest("library", "apple private", "", "");
            var profile = f.profile("menu", 1, "library");
            f.publish("rag", profile);
            var run = f.claim(f.submit(f.caller("", ""), "rag", "apple"));
            var barrier = new CountDownLatch(1);
            var retrieval =
                    threads.submit(
                            () -> {
                                barrier.await();
                                try {
                                    var result =
                                            f.knowledge.retrieveForRun(
                                                    run, "apple", true, 10, 8000);
                                    assertEquals(Set.of("apple private"), texts(result));
                                } catch (CancellationException | ApiProblem fenced) {
                                    /* Revocation won. */
                                }
                                return null;
                            });
            var revoke =
                    threads.submit(
                            () -> {
                                barrier.await();
                                return f.knowledge.deleteDocument(
                                        "alpha",
                                        "library",
                                        (String) document.get("document_id"),
                                        f.library("library").revision(),
                                        "test");
                            });
            barrier.countDown();
            retrieval.get(10, TimeUnit.SECONDS);
            assertEquals(true, revoke.get(10, TimeUnit.SECONDS).get("deleted"));
            assertEquals("CANCELLED", f.base.store.run(run.id()).status());
            assertFalse(f.base.store.renew(run, 60000));
            assertFalse(
                    f.base.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
            f.base.store.complete(run, "{\"answer\":\"late\"}");
            assertEquals("CANCELLED", f.base.store.run(run.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationAddsEmptyCatalogWithoutChangingExistingRunsOrGrantingNativePrivileges(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("61")
                            .load();
            old.clean();
            old.migrate();
            var binding = DurableStoreTest.bind(f.store);
            DurableStoreTest.legacyRun(f, binding, "saved request");
            var before = f.db.queryForList("SELECT * FROM agent_run ORDER BY run_id");
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("62").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(before, f.db.queryForList("SELECT * FROM agent_run ORDER BY run_id"));
            for (String table :
                    List.of(
                            "agent_api_knowledge_library",
                            "agent_api_knowledge_document",
                            "agent_api_knowledge_chunk",
                            "agent_api_retrieval_profile",
                            "agent_api_task_knowledge"))
                assertEquals(
                        0, f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
    }

    @Test
    void configurationRejectsMalformedUnicodeAliasesAndUnsupportedRetrievalModes() {
        assertThrows(
                ApiProblem.class,
                () ->
                        new ApplicationKnowledge.Library(
                                "Upper", 0, "x", true, "APPLICATION", Set.of("generate")));
        assertThrows(
                ApiProblem.class,
                () -> new ApplicationKnowledge.DocumentInput("x", "source", "\uD800", "", ""));
        assertThrows(
                ApiProblem.class,
                () ->
                        new ApplicationKnowledge.DocumentInput(
                                "x", "source", "zero\u0000byte", "", ""));
        assertEquals(
                64000,
                TextTerms.characters(
                        new ApplicationKnowledge.DocumentInput(
                                        "x", "source", "😀".repeat(64000), "", "")
                                .text()));
        assertEquals(
                413,
                assertThrows(
                                ApiProblem.class,
                                () ->
                                        new ApplicationKnowledge.DocumentInput(
                                                "x", "source", "x".repeat(64001), "", ""))
                        .status);
        assertThrows(
                ApiProblem.class,
                () ->
                        new ApplicationKnowledge.Profile(
                                "menu",
                                1,
                                "alpha",
                                List.of("library"),
                                "vector",
                                1,
                                100,
                                0,
                                0,
                                0,
                                1));
        assertThrows(
                ApiProblem.class,
                () ->
                        new ApplicationKnowledge.Profile(
                                "menu",
                                1,
                                "alpha",
                                List.of("library"),
                                "bm25",
                                1,
                                100,
                                Double.NaN,
                                0,
                                0,
                                1));
        assertThrows(
                ApiProblem.class,
                () ->
                        new ApplicationKnowledge.Profile(
                                "menu",
                                1,
                                "alpha",
                                List.of("library", "library"),
                                "bm25",
                                1,
                                100,
                                0,
                                0,
                                0,
                                1));
    }
}
