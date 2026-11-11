package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.security.SharedKnowledge;
import org.streamagent.domain.security.TenantAdministration;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class DelegatedKnowledgeTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static SharedKnowledge.Library library(String id, long revision, Set<String> agents) {
        return new SharedKnowledge.Library(
                id, revision, id, true, Set.of("alice"), Set.of("reader"), agents, 0);
    }

    static void grant(TenantAdministrationTest.Setup s, Set<String> caps, Set<String> agents) {
        var old = s.service.grant("a", "admin");
        s.service.updateGrant(
                "a",
                new TenantAdministration.Grant(
                        "admin",
                        old.revision(),
                        true,
                        caps,
                        TenantAdministrationTest.ENVELOPE,
                        agents,
                        0),
                "platform");
    }

    @ParameterizedTest
    @MethodSource("databases")
    void knowledgeIsIndependentAuthorityAndDoesNotManufactureBusinessScopesOrRoleManagement(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true);
            grant(
                    s,
                    Set.of("members", "roles", "audit", "accounts", "credentials"),
                    Set.of("default"));
            assertThrows(
                    TenantAdministration.Denied.class, () -> s.service.knowledgeLibraries(s.jwt()));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.updateKnowledgeLibrary(
                                    s.jwt(), library("team", 0, Set.of("default"))));
            grant(s, Set.of("knowledge"), Set.of("default"));
            assertEquals(
                    1,
                    s.service
                            .updateKnowledgeLibrary(s.jwt(), library("team", 0, Set.of("default")))
                            .revision());
            var document =
                    s.service.addKnowledgeDocument(
                            s.jwt(), "team", 1, "Manual", "team", "orchid shared");
            assertNotNull(document.get("document_id"));
            assertEquals(1, ((List<?>) s.service.knowledgeLibraries(s.jwt()).get("items")).size());
            assertEquals(
                    1,
                    ((List<?>) s.service.knowledgeDocuments(s.jwt(), "team").get("items")).size());
            assertFalse(
                    s.s.security.currentIdentity(s.jwt()).permissions().contains("knowledge:read"));
            assertThrows(TenantAdministration.Denied.class, () -> s.service.roles(s.jwt()));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.updateMember(
                                    s.jwt(), TenantAdministrationTest.member("alice", 1, false)));
            String roles = s.s.json.valueToTree(s.service.knowledgeReaderRoles(s.jwt())).toString();
            assertTrue(roles.contains("reader"));
            assertFalse(roles.contains("permissions"));
            assertFalse(roles.contains("allowedAgents"));
            assertFalse(
                    s.s.json
                            .valueToTree(s.service.knowledgeAgents(s.jwt()))
                            .toString()
                            .contains("systemPrompt"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void oldAndNewAgentEnvelopesProtectPoliciesDocumentsAndListing(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true);
            grant(s, Set.of("knowledge"), Set.of("default"));
            s.knowledge.update("a", library("wide", 0, Set.of("default", "secret")), "platform");
            s.knowledge.ingest("a", "wide", 1, "Secret", "", "private content", "platform");
            assertEquals(0, ((List<?>) s.service.knowledgeLibraries(s.jwt()).get("items")).size());
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.knowledgeDocuments(s.jwt(), "wide"));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.updateKnowledgeLibrary(
                                    s.jwt(), library("wide", 2, Set.of("default"))));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.addKnowledgeDocument(
                                    s.jwt(), "wide", 2, "Probe", "", "not written"));
            String doc =
                    s.knowledge.documents("a", "wide").getFirst().get("document_id").toString();
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.deleteKnowledgeDocument(s.jwt(), "wide", doc, 2));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () ->
                            s.service.updateKnowledgeLibrary(
                                    s.jwt(), library("new-wide", 0, Set.of("default", "secret"))));
            assertEquals(2, s.knowledge.library("a", "wide").revision());
            assertEquals(1, s.knowledge.documents("a", "wide").size());
            s.service.updateKnowledgeLibrary(s.jwt(), library("team", 0, Set.of("default")));
            grant(s, Set.of("knowledge"), Set.of());
            assertEquals(0, ((List<?>) s.service.knowledgeLibraries(s.jwt()).get("items")).size());
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.knowledgeDocuments(s.jwt(), "team"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tenantCaseAndIdentityAreNeverTakenFromResourceParameters(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true);
            grant(s, Set.of("knowledge"), Set.of("default"));
            s.service.updateKnowledgeLibrary(s.jwt(), library("team", 0, Set.of("default")));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.knowledgeLibraries(s.jwt("other", "admin")));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.knowledgeLibraries(s.jwt("A", "admin")));
            assertThrows(
                    TenantAdministration.Denied.class,
                    () -> s.service.knowledgeLibraries(s.jwt("a", "alice")));
            assertTrue(s.knowledge.libraries("other").isEmpty());
            assertTrue(s.knowledge.libraries("A").isEmpty());
            var unknown =
                    new SharedKnowledge.Library(
                            "unknown",
                            0,
                            "unknown",
                            true,
                            Set.of("outside"),
                            Set.of(),
                            Set.of("default"),
                            0);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> s.service.updateKnowledgeLibrary(s.jwt(), unknown));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void optimisticVersionAndAuditRollbackAlsoRollBackDependentRunAndConnectionFencing(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new TenantAdministrationTest.Setup(f, true);
            grant(s, Set.of("knowledge"), Set.of("default"));
            s.service.updateKnowledgeLibrary(s.jwt(), library("team", 0, Set.of("default")));
            s.org.updateRole(
                    "a",
                    TenantAdministrationTest.role(
                            "writer",
                            1,
                            Set.of("runs:read", "runs:execute", "knowledge:read"),
                            Set.of("default")),
                    "platform");
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("shared", s.knowledge);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    s.s.security, "sharedKnowledge", beans.getBeanProvider(SharedKnowledge.class));
            var c = s.s.create("a", "alice");
            var b = s.s.attach(c);
            var run =
                    f.store.claim(
                            f.store.accept(b, DurableStoreTest.command(1, "pending")).runId(),
                            "worker",
                            30000);
            f.db.update(
                    "INSERT INTO"
                        + " agent_session_knowledge(session_id,tenant_id,library_id,first_used_at)"
                        + " VALUES(?,?,?,?)",
                    c.session_id(),
                    "a",
                    "team",
                    f.store.now());
            // Force the second audit insertion to fail while the resource mutation's audit
            // succeeds.
            f.db.execute(
                    "ALTER TABLE agent_admin_audit ADD CONSTRAINT reject_delegated_knowledge CHECK"
                            + " (action_name<>'delegated_change' OR details_json NOT LIKE"
                            + " '%knowledge_document_add%')");
            var failure =
                    assertThrows(
                            org.springframework.dao.DataAccessException.class,
                            () ->
                                    s.service.addKnowledgeDocument(
                                            s.jwt(), "team", 1, "Manual", "", "sensitive body"));
            assertTrue(
                    failure.getMessage()
                            .toLowerCase(java.util.Locale.ROOT)
                            .contains("reject_delegated_knowledge"));
            assertTrue(s.knowledge.documents("a", "team").isEmpty());
            assertEquals(1, s.knowledge.library("a", "team").revision());
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(b));
            f.db.execute(
                    "ALTER TABLE agent_admin_audit DROP "
                            + (backend.equals("h2") ? "CONSTRAINT" : "CHECK")
                            + " reject_delegated_knowledge");
            s.service.addKnowledgeDocument(s.jwt(), "team", 1, "Manual", "", "sensitive body");
            assertFalse(f.store.active(run));
            assertFalse(f.store.owns(b));
            assertThrows(
                    SharedKnowledge.Conflict.class,
                    () ->
                            s.service.addKnowledgeDocument(
                                    s.jwt(), "team", 1, "Stale", "", "not written"));
            String audit =
                    f.db.queryForList(
                                    "SELECT details_json FROM agent_admin_audit WHERE"
                                            + " tenant_id='a'",
                                    String.class)
                            .toString();
            assertFalse(audit.contains("sensitive body"));
            assertTrue(audit.contains("knowledge_document_add"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void waitingWriteRechecksRevokedGrantAndChangedLibraryScopeUnderTenantLock(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new TenantAdministrationTest.Setup(f, true);
            grant(s, Set.of("knowledge"), Set.of("default"));
            s.service.updateKnowledgeLibrary(s.jwt(), library("team", 0, Set.of("default")));
            var started = new CountDownLatch(1);
            var waiting = new java.util.concurrent.atomic.AtomicReference<Future<?>>();
            s.s.governance.tenant(
                    "a",
                    () -> {
                        waiting.set(
                                pool.submit(
                                        () -> {
                                            started.countDown();
                                            return s.service.addKnowledgeDocument(
                                                    s.jwt(),
                                                    "team",
                                                    1,
                                                    "Manual",
                                                    "",
                                                    "must not write");
                                        }));
                        try {
                            assertTrue(started.await(5, TimeUnit.SECONDS));
                            assertThrows(
                                    TimeoutException.class,
                                    () -> waiting.get().get(150, TimeUnit.MILLISECONDS));
                        } catch (InterruptedException ex) {
                            throw new RuntimeException(ex);
                        }
                        var old = s.service.grant("a", "admin");
                        s.service.updateGrant(
                                "a",
                                new TenantAdministration.Grant(
                                        "admin",
                                        old.revision(),
                                        false,
                                        old.capabilities(),
                                        old.permissions(),
                                        old.allowedAgents(),
                                        0),
                                "platform");
                        return null;
                    });
            var failure =
                    assertThrows(
                            ExecutionException.class,
                            () -> waiting.get().get(10, TimeUnit.SECONDS));
            assertInstanceOf(TenantAdministration.Denied.class, failure.getCause());
            assertTrue(s.knowledge.documents("a", "team").isEmpty());
            grant(s, Set.of("knowledge"), Set.of("default"));
            var scopeStarted = new CountDownLatch(1);
            s.s.governance.tenant(
                    "a",
                    () -> {
                        waiting.set(
                                pool.submit(
                                        () -> {
                                            scopeStarted.countDown();
                                            return s.service.updateKnowledgeLibrary(
                                                    s.jwt(), library("team", 1, Set.of("default")));
                                        }));
                        try {
                            assertTrue(scopeStarted.await(5, TimeUnit.SECONDS));
                            assertThrows(
                                    TimeoutException.class,
                                    () -> waiting.get().get(150, TimeUnit.MILLISECONDS));
                        } catch (InterruptedException ex) {
                            throw new RuntimeException(ex);
                        }
                        s.knowledge.update(
                                "a", library("team", 1, Set.of("default", "secret")), "platform");
                        return null;
                    });
            var changed =
                    assertThrows(
                            ExecutionException.class,
                            () -> waiting.get().get(10, TimeUnit.SECONDS));
            assertInstanceOf(TenantAdministration.Denied.class, changed.getCause());
            assertEquals(
                    Set.of("default", "secret"), s.knowledge.library("a", "team").allowedAgents());
        }
    }
}
