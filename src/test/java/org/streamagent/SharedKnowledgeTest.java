package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.SharedKnowledge;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class SharedKnowledgeTest {
    @ParameterizedTest
    @MethodSource("databases")
    void agentLibraryFilterNarrowsUserAuthorizedLibrariesBeforeRanking(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "one", Set.of("alice"), Set.of());
            x.library("a", "two", Set.of("alice"), Set.of());
            x.ingest("a", "one", "orchid permitted");
            x.ingest("a", "two", "orchid excluded");
            var c = x.session("a", "alice");
            var hits =
                    x.shared.retrieve(
                            c.session_id(),
                            id -> id.equals("one"),
                            chunks -> {
                                assertEquals(1, chunks.size());
                                assertEquals("one", chunks.getFirst().library());
                                var chunk = chunks.getFirst();
                                return List.of(
                                        new org.streamagent.domain.context.Retriever.Hit(
                                                chunk.id(),
                                                chunk.document(),
                                                chunk.title(),
                                                chunk.source(),
                                                1,
                                                chunk.body()));
                            });
            assertEquals(1, hits.size());
            assertFalse(hits.getFirst().text().contains("excluded"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentLibraryImportsShareTenantCapacityWithoutBlockingAnotherTenant(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var x = new Setup(f);
            x.library("a", "one", Set.of(), Set.of("reader"));
            x.library("a", "two", Set.of(), Set.of("reader"));
            var original = x.ingest("a", "one", "original seed");
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < SharedKnowledge.MAX_CHUNKS - 2; i++)
                rows.add(
                        new Object[] {
                            "a",
                            "one",
                            original.get("document_id"),
                            UUID.randomUUID().toString(),
                            i + 1,
                            "seed",
                            "{\"seed\":1}",
                            1
                        });
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_shared_chunk(tenant_id,library_id,document_id,chunk_id,ordinal,body,term_frequencies,token_count)"
                        + " VALUES(?,?,?,?,?,?,?,?)",
                    rows);
            long auditBefore =
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='a' AND"
                                    + " action_name='knowledge_document_added'",
                            Long.class);
            var second =
                    new SharedKnowledge(
                            f.db,
                            x.s.json,
                            f.store,
                            x.s.governance,
                            x.org,
                            x.s.security,
                            x.s.audit);
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<Boolean>>();
            for (String library : List.of("one", "two")) {
                var node = library.equals("one") ? x.shared : second;
                long revision = node.library("a", library).revision();
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        node.ingest(
                                                "a",
                                                library,
                                                revision,
                                                "New",
                                                "source",
                                                "new body " + library,
                                                "platform");
                                        return true;
                                    } catch (IllegalArgumentException ex) {
                                        assertEquals(
                                                "shared knowledge quota exceeded", ex.getMessage());
                                        return false;
                                    }
                                }));
            }
            gate.countDown();
            int accepted = 0;
            for (var attempt : attempts) if (attempt.get(15, TimeUnit.SECONDS)) accepted++;
            assertEquals(1, accepted);
            assertEquals(
                    SharedKnowledge.MAX_CHUNKS,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_shared_chunk WHERE tenant_id='a'",
                            Integer.class));
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_shared_document WHERE tenant_id='a'",
                            Integer.class));
            assertEquals(
                    auditBefore + 1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='a' AND"
                                    + " action_name='knowledge_document_added'",
                            Long.class));
            assertEquals(
                    original,
                    x.ingest("a", "one", "original seed"),
                    "idempotent import needs no additional capacity");
            var added =
                    f.db.queryForMap(
                            "SELECT library_id,document_id FROM agent_shared_document WHERE"
                                    + " tenant_id='a' AND document_id<>?",
                            original.get("document_id"));
            String addedLibrary = (String) added.get("library_id"),
                    addedDocument = (String) added.get("document_id");
            long revision = x.shared.library("a", addedLibrary).revision();
            assertThrows(
                    SharedKnowledge.Conflict.class,
                    () ->
                            x.shared.deleteDocument(
                                    "a", addedLibrary, addedDocument, revision - 1, "platform"));
            assertEquals(
                    SharedKnowledge.MAX_CHUNKS,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_shared_chunk WHERE tenant_id='a'",
                            Integer.class));
            assertTrue(
                    x.shared.deleteDocument(
                            "a", addedLibrary, addedDocument, revision, "platform"));
            assertEquals(
                    SharedKnowledge.MAX_CHUNKS - 1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_shared_chunk WHERE tenant_id='a'",
                            Integer.class));
            String waiting = addedLibrary.equals("one") ? "two" : "one";
            assertNotNull(x.ingest("a", waiting, "new body " + waiting).get("document_id"));
            assertEquals(
                    SharedKnowledge.MAX_CHUNKS,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_shared_chunk WHERE tenant_id='a'",
                            Integer.class));
            x.library("other", "independent", Set.of(), Set.of("reader"));
            assertNotNull(
                    x.ingest("other", "independent", "another tenant still has capacity")
                            .get("document_id"));
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final Set<String> SCOPES =
            Set.of(
                    "runs:read",
                    "runs:execute",
                    "tool:math_calculate",
                    "knowledge:read",
                    "tool:knowledge_search");

    static final class Setup {
        final DurableStoreTest.Fixture f;
        final UserAccessPolicyTest.Setup s;
        final OrganizationAccess org;
        final SharedKnowledge shared;
        final KnowledgeService knowledge;

        Setup(DurableStoreTest.Fixture f) {
            this.f = f;
            s = new UserAccessPolicyTest.Setup(f);
            org = new OrganizationAccess(f.db, s.json, s.governance, f.store, s.audit);
            shared =
                    new SharedKnowledge(
                            f.db, s.json, f.store, s.governance, org, s.security, s.audit);
            var beans = new StaticListableBeanFactory();
            beans.addBean("organization", org);
            beans.addBean("shared", shared);
            ReflectionTestUtils.setField(
                    s.security, "organizations", beans.getBeanProvider(OrganizationAccess.class));
            ReflectionTestUtils.setField(
                    s.security, "sharedKnowledge", beans.getBeanProvider(SharedKnowledge.class));
            knowledge = new KnowledgeService(f.db, f.store, s.json);
            ReflectionTestUtils.setField(knowledge, "sharedKnowledge", shared);
            for (String tenant : List.of("a", "A", "other")) {
                org.update(
                        new OrganizationAccess.Organization(tenant, 0, tenant, true, true, 0),
                        "platform");
                org.updateRole(
                        tenant,
                        new OrganizationAccess.Role(
                                "reader", 0, "Reader", true, SCOPES, Set.of("default"), 0),
                        "platform");
                org.updateMember(
                        tenant,
                        new OrganizationAccess.Member(
                                "alice", 0, "Alice", true, Set.of("reader"), 0),
                        "platform");
                org.updateMember(
                        tenant,
                        new OrganizationAccess.Member("bob", 0, "Bob", true, Set.of("reader"), 0),
                        "platform");
            }
        }

        SharedKnowledge.Library library(
                String tenant, String id, Set<String> users, Set<String> roles) {
            return shared.update(
                    tenant,
                    new SharedKnowledge.Library(
                            id, 0, id, true, users, roles, Set.of("default"), 0),
                    "platform");
        }

        Map<String, Object> ingest(String tenant, String id, String body) {
            return shared.ingest(
                    tenant,
                    id,
                    shared.library(tenant, id).revision(),
                    "Manual",
                    "source",
                    body,
                    "platform");
        }

        DurableStore.Credentials session(String tenant, String user) {
            return f.store.create(
                    UUID.randomUUID().toString(),
                    new SessionSecurity.Identity(
                            tenant, user, SCOPES, Map.of(), System.currentTimeMillis() + 120000));
        }

        SharedKnowledge.Library replace(
                String tenant,
                String id,
                boolean enabled,
                Set<String> users,
                Set<String> roles,
                Set<String> agents) {
            var old = shared.library(tenant, id);
            return shared.update(
                    tenant,
                    new SharedKnowledge.Library(
                            id, old.revision(), old.name(), enabled, users, roles, agents, 0),
                    "platform");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void retrievalCombinesPrivateAndOnlyAuthorizedSharedCorporaAndRecordsSelectedSources(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of(), Set.of("reader"));
            x.ingest("a", "team", "orchid shared handbook");
            x.library("a", "secret", Set.of("bob"), Set.of());
            x.ingest("a", "secret", "orchid secret-only");
            x.library("A", "team", Set.of("alice"), Set.of());
            x.ingest("A", "team", "orchid uppercase-tenant");
            x.library("other", "team", Set.of("alice"), Set.of());
            x.ingest("other", "team", "orchid foreign-tenant");
            var c = x.session("a", "alice");
            x.knowledge.ingest(c.session_id(), "Private", "local", "orchid private notes");
            var hits = x.knowledge.retrieve(c.session_id(), "orchid", 10, 8000);
            assertEquals(2, hits.size());
            assertTrue(hits.stream().anyMatch(h -> h.text().contains("shared handbook")));
            assertTrue(hits.stream().anyMatch(h -> h.text().contains("private notes")));
            assertEquals(
                    List.of("team"),
                    f.db.queryForList(
                            "SELECT library_id FROM agent_session_knowledge WHERE session_id=?",
                            String.class,
                            c.session_id()));
            var unused = x.session("a", "alice");
            assertTrue(x.knowledge.retrieve(unused.session_id(), "nonexistent", 4, 4000).isEmpty());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session_knowledge WHERE session_id=?",
                            Integer.class,
                            unused.session_id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void revocationFencesConsumerConnectionsRunsAndEverySubsequentIdentityProof(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            x.ingest("a", "team", "orchid shared knowledge");
            var used = x.session("a", "alice");
            var binding = x.s.attach(used);
            var run =
                    f.store.claim(
                            f.store.accept(binding, DurableStoreTest.command(1, "orchid")).runId(),
                            "worker",
                            10000);
            var untouched = x.session("a", "bob");
            var other = x.s.attach(untouched);
            assertEquals(1, x.knowledge.retrieve(used.session_id(), "orchid", 4, 4000).size());
            x.replace("a", "team", true, Set.of("bob"), Set.of(), Set.of("default"));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertFalse(f.store.active(run));
            assertFalse(f.store.owns(binding));
            assertTrue(f.store.owns(other));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.s.security.identity(used.session_id()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            x.s.security.requireCaller(
                                    used.session_id(),
                                    x.s.identity("a", "alice"),
                                    "runs:read",
                                    false));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            f.store.authenticate(
                                    used.session_id(),
                                    used.resume_token(),
                                    used.client_stream_id()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.knowledge.retrieve(used.session_id(), "orchid", 4, 4000));
            var fresh = x.session("a", "alice");
            assertTrue(x.knowledge.retrieve(fresh.session_id(), "orchid", 4, 4000).isEmpty());
            x.replace("a", "team", true, Set.of("alice"), Set.of(), Set.of("default"));
            assertNotNull(x.s.security.identity(used.session_id()));
            assertFalse(f.store.active(run));
            assertFalse(f.store.owns(binding));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void roleDisableAgentScopeAndBusinessPermissionCannotBeBypassedByResourceAcl(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of(), Set.of("reader"));
            x.ingest("a", "team", "orchid shared");
            var c = x.session("a", "alice");
            assertEquals(1, x.knowledge.retrieve(c.session_id(), "orchid", 4, 4000).size());
            var role = x.org.role("a", "reader");
            x.org.updateRole(
                    "a",
                    new OrganizationAccess.Role(
                            role.id(),
                            role.revision(),
                            role.name(),
                            false,
                            role.permissions(),
                            role.allowedAgents(),
                            0),
                    "platform");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.s.security.identity(c.session_id()));
            x.org.updateRole(
                    "a",
                    new OrganizationAccess.Role(
                            role.id(),
                            role.revision() + 1,
                            role.name(),
                            true,
                            role.permissions(),
                            role.allowedAgents(),
                            0),
                    "platform");
            assertNotNull(x.s.security.identity(c.session_id()));
            x.replace("a", "team", true, Set.of("alice"), Set.of(), Set.of("different"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.s.security.identity(c.session_id()));
            x.replace("a", "team", true, Set.of("alice"), Set.of(), Set.of("default"));
            x.s.policy.update("a", "alice", Set.of("runs:read", "runs:execute"), 0, "platform");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.s.security.identity(c.session_id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void contentChangesFenceConsumersWhileRevisionConflictAndAuditFailureRollBackEverything(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            var doc = x.ingest("a", "team", "orchid shared");
            var c = x.session("a", "alice");
            var b = x.s.attach(c);
            x.knowledge.retrieve(c.session_id(), "orchid", 4, 4000);
            long revision = x.shared.library("a", "team").revision();
            assertThrows(
                    SharedKnowledge.Conflict.class,
                    () ->
                            x.shared.deleteDocument(
                                    "a",
                                    "team",
                                    doc.get("document_id").toString(),
                                    revision - 1,
                                    "platform"));
            assertTrue(f.store.owns(b));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            x.shared.deleteDocument(
                                    "a",
                                    "team",
                                    doc.get("document_id").toString(),
                                    revision,
                                    "x".repeat(129)));
            assertEquals(1, x.shared.documents("a", "team").size());
            assertEquals(revision, x.shared.library("a", "team").revision());
            assertTrue(f.store.owns(b));
            assertTrue(
                    x.shared.deleteDocument(
                            "a", "team", doc.get("document_id").toString(), revision, "platform"));
            assertFalse(f.store.owns(b));
            assertNotNull(x.s.security.identity(c.session_id()));
            assertTrue(x.knowledge.retrieve(c.session_id(), "orchid", 4, 4000).isEmpty());
            x.replace("a", "team", false, Set.of("alice"), Set.of(), Set.of("default"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.s.security.identity(c.session_id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void selectedReadAndAclWriteSerializeWithoutAnUntrackedKnowledgeWindow(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            x.ingest("a", "team", "orchid shared");
            var c = x.session("a", "alice");
            var b = x.s.attach(c);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var writing = new CountDownLatch(1);
            var read =
                    pool.submit(
                            () ->
                                    x.shared.retrieve(
                                            c.session_id(),
                                            chunks -> {
                                                entered.countDown();
                                                try {
                                                    assertTrue(release.await(10, TimeUnit.SECONDS));
                                                } catch (InterruptedException ex) {
                                                    throw new RuntimeException(ex);
                                                }
                                                var chunk = chunks.getFirst();
                                                return List.of(
                                                        new org.streamagent.domain.context.Retriever
                                                                .Hit(
                                                                chunk.id(),
                                                                chunk.document(),
                                                                chunk.title(),
                                                                chunk.source(),
                                                                1,
                                                                chunk.body()));
                                            }));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var write =
                    pool.submit(
                            () -> {
                                writing.countDown();
                                return x.replace(
                                        "a",
                                        "team",
                                        false,
                                        Set.of("alice"),
                                        Set.of(),
                                        Set.of("default"));
                            });
            assertTrue(writing.await(10, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> write.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            assertEquals(1, read.get(10, TimeUnit.SECONDS).size());
            assertFalse(write.get(10, TimeUnit.SECONDS).enabled());
            assertFalse(f.store.owns(b));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.s.security.identity(c.session_id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unknownReferencesUnmanagedOrganizationsAndStaleRevisionsAreRejectedWithoutDocumentLeakage(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            x.ingest("a", "team", "orchid secret");
            assertThrows(SharedKnowledge.Missing.class, () -> x.shared.documents("other", "team"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> x.library("a", "unknown", Set.of("nobody"), Set.of()));
            assertThrows(
                    OrganizationAccess.Missing.class,
                    () -> x.library("a", "unknown", Set.of(), Set.of("unknown")));
            var old = x.shared.library("a", "team");
            x.replace("a", "team", true, Set.of("bob"), Set.of(), Set.of("default"));
            assertThrows(
                    SharedKnowledge.Conflict.class, () -> x.shared.update("a", old, "platform"));
            x.org.update(
                    new OrganizationAccess.Organization(
                            "unmanaged", 0, "Unmanaged", false, true, 0),
                    "platform");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.library("unmanaged", "team", Set.of(), Set.of()));
            String audit =
                    f.db.queryForList(
                                    "SELECT details_json FROM agent_admin_audit WHERE action_name"
                                            + " LIKE 'knowledge_%'",
                                    String.class)
                            .toString();
            assertFalse(audit.contains("orchid secret"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void modelContextToolRetrievalAndNarrowRunCeilingShareTheSameAcl(String backend)
            throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            x.ingest("a", "team", "orchid SHARED_REFERENCE");
            var c = x.session("a", "alice");
            var binding = x.s.attach(c);
            var narrow =
                    new SessionSecurity.Identity(
                            "a",
                            "alice",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            System.currentTimeMillis() + 120000);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "orchid"), narrow)
                                    .runId(),
                            "context-worker",
                            10000);
            var telemetry =
                    new org.streamagent.infrastructure.observability.ExecutionTelemetry(
                            io.micrometer.tracing.Tracer.NOOP, meters);
            var memory =
                    new org.streamagent.domain.context.MemoryService(
                            f.db,
                            f.store,
                            new org.streamagent.bootstrap.deployment.DeploymentSettings("all"));
            var context =
                    new org.streamagent.domain.context.ContextService(
                            x.knowledge,
                            memory,
                            f.store,
                            f.db,
                            telemetry,
                            true,
                            false,
                            16000,
                            x.s.json);
            ReflectionTestUtils.setField(context, "security", x.s.security);
            try (var ignored = x.s.security.openRunPermissions(run)) {
                assertFalse(
                        f.store
                                .json(context.prepare(run, "orchid", ""))
                                .contains("SHARED_REFERENCE"));
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_session_knowledge WHERE session_id=?",
                                Integer.class,
                                c.session_id()));
            }
            var wider =
                    f.store.claim(
                            f.store.accept(binding, DurableStoreTest.command(2, "orchid")).runId(),
                            "context-worker",
                            10000);
            assertTrue(
                    f.store
                            .json(context.prepare(wider, "orchid", ""))
                            .contains("SHARED_REFERENCE"));
            var settings =
                    new org.streamagent.domain.tools.ToolSettings(
                            true, false, List.of("knowledge_search"), 8, 3, 20000, 8000, 24000, "");
            var registry =
                    new org.streamagent.worker.tools.ToolRegistry(
                            settings, f.store, x.knowledge, memory, x.s.json);
            ReflectionTestUtils.setField(registry, "security", x.s.security);
            assertTrue(registry.snapshot(c.session_id()).containsKey("knowledge_search"));
            var tool = registry.snapshot(c.session_id()).get("knowledge_search");
            assertTrue(
                    f.store
                            .json(
                                    tool.invoker()
                                            .invoke(
                                                    new org.streamagent.worker.tools.ToolRegistry
                                                            .Invocation(
                                                            wider,
                                                            "shared-call",
                                                            System.nanoTime()
                                                                    + TimeUnit.SECONDS.toNanos(10),
                                                            ""),
                                                    x.s.json.readTree("{\"query\":\"orchid\"}")))
                            .contains("SHARED_REFERENCE"));
            x.replace("a", "team", false, Set.of("alice"), Set.of(), Set.of("default"));
            assertFalse(
                    f.store.fenced(
                            wider, () -> fail("stale shared context must not be committed")));
            assertThrows(
                    DurableStore.ProtocolException.class, () -> registry.snapshot(c.session_id()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> context.prepare(wider, "orchid", ""));
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void foreignKeysRejectCrossTenantDependenciesAndDocumentChunks(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            var doc = x.ingest("a", "team", "orchid shared");
            x.library("other", "team", Set.of("alice"), Set.of());
            var c = x.session("a", "alice");
            assertThrows(
                    org.springframework.dao.DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_session_knowledge(session_id,tenant_id,library_id,first_used_at)"
                                        + " VALUES(?,?,?,?)",
                                    c.session_id(),
                                    "other",
                                    "team",
                                    f.store.now()));
            assertThrows(
                    org.springframework.dao.DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_shared_chunk(tenant_id,library_id,document_id,chunk_id,ordinal,body,term_frequencies,token_count)"
                                        + " VALUES(?,?,?,?,?,?,?,?)",
                                    "other",
                                    "team",
                                    doc.get("document_id"),
                                    UUID.randomUUID().toString(),
                                    0,
                                    "secret",
                                    "{}",
                                    1));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v19UpgradePreservesPrivateKnowledgeExistingIdentityAndActiveExecution(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .cleanDisabled(false)
                    .load()
                    .clean();
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .target("19")
                    .load()
                    .migrate();
            f.legacyOutput(true);
            // Populate the V19 contract directly: current accept/claim also write
            // the execution journal introduced in V34.
            var s = new UserAccessPolicyTest.Setup(f);
            String session = UUID.randomUUID().toString(),
                    runId = UUID.randomUUID().toString(),
                    command = UUID.randomUUID().toString();
            String token = UUID.randomUUID() + "-" + UUID.randomUUID(),
                    stream = "legacy_shared_knowledge";
            long at = f.store.now(), expires = at + 120000;
            var identity = s.identity("legacy", "alice");
            f.db.update(
                    "INSERT INTO"
                        + " agent_tenant_policy(tenant_id,max_active_runs,daily_tokens,monthly_tokens,updated_at)"
                        + " VALUES('legacy',100,100000,200000,?)",
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_session(session_id,token_hash,client_stream_id,client_seq,connection_epoch,created_at,tenant_id,user_id,identity_json,identity_expires_at,agent_id,connection_lease_until)"
                        + " VALUES(?,?,?,1,7,?,'legacy','alice',?,?,'default',?)",
                    session,
                    org.streamagent.domain.access.ApiAccess.hash(token),
                    stream,
                    at,
                    f.store.json(identity),
                    identity.expiresAt(),
                    expires);
            f.db.update(
                    "INSERT INTO agent_command(command_id,session_id,client_seq,fingerprint,run_id)"
                            + " VALUES(?,?,1,'legacy-fixture',?)",
                    command,
                    session,
                    runId);
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,execution_epoch,owner_id,lease_until,created_at,updated_at,started_at,caller_permissions_json)"
                        + " VALUES(?,?,?,'RUNNING','orchid','',3,'legacy-worker',?,?,?,?,?)",
                    runId,
                    session,
                    command,
                    expires,
                    at,
                    at,
                    at,
                    f.store.json(identity.permissions()));
            var c = new DurableStore.Credentials(session, token, stream);
            var b = new DurableStore.Binding(session, 7, 2, 0, 0);
            var run = f.store.run(runId);
            // Seed only V19 columns. Current knowledge writers/readers require the V57 version
            // metadata.
            String document = UUID.randomUUID().toString(),
                    chunk = UUID.randomUUID().toString(),
                    body = "orchid legacy private";
            String fingerprint =
                    org.streamagent.domain.context.TextTerms.hash(
                            f.store.json(List.of("Legacy", "private", body)));
            f.db.update(
                    "INSERT INTO"
                        + " agent_document(document_id,session_id,fingerprint,title,source,created_at)"
                        + " VALUES(?,?,?,?,?,?)",
                    document,
                    session,
                    fingerprint,
                    "Legacy",
                    "private",
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_chunk(chunk_id,document_id,session_id,ordinal,body,term_frequencies,token_count)"
                        + " VALUES(?,?,?,0,?,?,3)",
                    chunk,
                    document,
                    session,
                    body,
                    "{\"orchid\":1,\"legacy\":1,\"private\":1}");
            var before =
                    f.db.queryForMap(
                            "SELECT * FROM agent_session WHERE session_id=?", c.session_id());
            var documentBefore =
                    f.db.queryForMap("SELECT * FROM agent_document WHERE document_id=?", document);
            org.springframework.jdbc.core.RowMapper<Map<String, Object>> legacyChunk =
                    (r, i) ->
                            Map.of(
                                    "chunk_id",
                                    r.getString("chunk_id"),
                                    "document_id",
                                    r.getString("document_id"),
                                    "session_id",
                                    r.getString("session_id"),
                                    "ordinal",
                                    r.getInt("ordinal"),
                                    "body",
                                    r.getString("body"),
                                    "term_frequencies",
                                    r.getString("term_frequencies"),
                                    "token_count",
                                    r.getInt("token_count"));
            var chunksBefore =
                    f.db.query(
                            "SELECT * FROM agent_chunk WHERE document_id=? ORDER BY ordinal",
                            legacyChunk,
                            document);
            var upgrade =
                    org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).load();
            int pending = upgrade.info().pending().length;
            assertTrue(pending > 0);
            assertEquals(pending, upgrade.migrate().migrationsExecuted);
            f.legacyOutput(false);
            var knowledge = new KnowledgeService(f.db, f.store, s.json);
            var org = new OrganizationAccess(f.db, s.json, s.governance, f.store, s.audit);
            var shared =
                    new SharedKnowledge(
                            f.db, s.json, f.store, s.governance, org, s.security, s.audit);
            var beans = new StaticListableBeanFactory();
            beans.addBean("shared", shared);
            ReflectionTestUtils.setField(
                    s.security, "sharedKnowledge", beans.getBeanProvider(SharedKnowledge.class));
            ReflectionTestUtils.setField(knowledge, "sharedKnowledge", shared);
            var migrated =
                    f.db.queryForMap(
                            "SELECT * FROM agent_session WHERE session_id=?", c.session_id());
            before.forEach((column, value) -> assertEquals(value, migrated.get(column), column));
            assertEquals(run, f.store.run(run.id()));
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(b));
            var documentAfter =
                    f.db.queryForMap("SELECT * FROM agent_document WHERE document_id=?", document);
            documentBefore.forEach(
                    (column, value) -> assertEquals(value, documentAfter.get(column), column));
            assertEquals(
                    chunksBefore,
                    f.db.query(
                            "SELECT * FROM agent_chunk WHERE document_id=? ORDER BY ordinal",
                            legacyChunk,
                            document));
            assertEquals(
                    List.of(
                            Map.of(
                                    "document_id",
                                    document,
                                    "title",
                                    "Legacy",
                                    "source",
                                    "private",
                                    "created_at",
                                    at,
                                    "revision",
                                    1L,
                                    "format",
                                    "text/plain",
                                    "index_version",
                                    "bm25-v1:700:80",
                                    "updated_at",
                                    at)),
                    knowledge.list(c.session_id()));
            assertNull(
                    f.db.queryForObject(
                            "SELECT original_content FROM agent_document WHERE document_id=?",
                            String.class,
                            document));
            var hits = knowledge.retrieve(c.session_id(), "orchid", 4, 4000);
            assertEquals(1, hits.size());
            var hit = hits.getFirst();
            assertEquals(chunk, hit.chunk_id());
            assertEquals(document, hit.document_id());
            assertEquals("Legacy", hit.title());
            assertEquals("private", hit.source());
            assertEquals(body, hit.text());
            assertTrue(hit.score() > 0);
            assertEquals(1L, hit.document_revision());
            assertEquals("bm25-v1:700:80", hit.index_version());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session_knowledge", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void maximumLibraryAclChecksResolveMembershipOnceAndObserveTheNextRoleChange(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            var c = x.session("a", "alice");
            for (int i = 0; i < SharedKnowledge.MAX_LIBRARIES; i++) {
                String id = "lib-" + i;
                x.library("a", id, Set.of(), Set.of("reader"));
                f.db.update(
                        "INSERT INTO"
                            + " agent_session_knowledge(session_id,tenant_id,library_id,first_used_at)"
                            + " VALUES(?,?,?,?)",
                        c.session_id(),
                        "a",
                        id,
                        f.store.now());
            }
            var counted = org.mockito.Mockito.spy(x.org);
            var shared =
                    new SharedKnowledge(
                            f.db,
                            x.s.json,
                            f.store,
                            x.s.governance,
                            counted,
                            x.s.security,
                            x.s.audit);
            shared.requireDependencies(c.session_id(), x.s.identity("a", "alice"), "default");
            org.mockito.Mockito.verify(counted, org.mockito.Mockito.times(1)).organization("a");
            org.mockito.Mockito.verify(counted, org.mockito.Mockito.times(1)).member("a", "alice");
            org.mockito.Mockito.verify(counted, org.mockito.Mockito.times(1)).roles("a");
            var role = x.org.role("a", "reader");
            x.org.updateRole(
                    "a",
                    new OrganizationAccess.Role(
                            role.id(),
                            role.revision(),
                            role.name(),
                            false,
                            role.permissions(),
                            role.allowedAgents(),
                            0),
                    "platform");
            org.mockito.Mockito.clearInvocations(counted);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            shared.requireDependencies(
                                    c.session_id(), x.s.identity("a", "alice"), "default"));
            org.mockito.Mockito.verify(counted, org.mockito.Mockito.times(1)).roles("a");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void createdDuplicateAndListedDocumentMetadataUseTheSamePublicFieldNames(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var x = new Setup(f);
            x.library("a", "team", Set.of("alice"), Set.of());
            var first =
                    x.shared.ingest(
                            "a",
                            "team",
                            1,
                            "Orchid manual",
                            "team source",
                            "orchid body",
                            "platform");
            assertEquals(Set.of("document_id", "title", "source", "created_at"), first.keySet());
            var duplicate =
                    x.shared.ingest(
                            "a",
                            "team",
                            2,
                            "Orchid manual",
                            "team source",
                            "orchid body",
                            "platform");
            assertEquals(first, duplicate);
            assertEquals(List.of(first), x.shared.documents("a", "team"));
            assertEquals(2, x.shared.library("a", "team").revision());
        }
    }
}
