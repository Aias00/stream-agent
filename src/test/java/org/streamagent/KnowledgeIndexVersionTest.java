package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.Retriever;
import org.streamagent.domain.context.TextDocumentImport;
import org.streamagent.domain.context.TextTerms;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

class KnowledgeIndexVersionTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static KnowledgeService service(DurableStoreTest.Fixture f) {
        return new KnowledgeService(f.db, f.store, new ObjectMapper());
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void textImportsRequireBoundedStrictUtf8AndNeverResolveMarkdownResources() {
        assertEquals(
                "# title\n![link](https://invalid.example/private)",
                TextDocumentImport.decode(
                        "text/markdown",
                        encoded("\uFEFF# title\n![link](https://invalid.example/private)")));
        assertThrows(
                IllegalArgumentException.class,
                () -> TextDocumentImport.decode("application/pdf", encoded("text")));
        assertThrows(
                IllegalArgumentException.class,
                () -> TextDocumentImport.decode("text/plain", "not base64"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        TextDocumentImport.decode(
                                "text/plain",
                                Base64.getEncoder()
                                        .encodeToString(new byte[] {(byte) 0xC3, 0x28})));
        assertThrows(
                IllegalArgumentException.class,
                () -> TextDocumentImport.decode("text/plain", encoded("a\0b")));
        assertThrows(
                IllegalArgumentException.class,
                () -> TextDocumentImport.decode("text/plain", encoded("x".repeat(64001))));
        assertEquals(
                64000,
                TextTerms.characters(
                        TextDocumentImport.decode("text/plain", encoded("😀".repeat(64000)))));
        assertThrows(
                IllegalArgumentException.class,
                () -> TextDocumentImport.decode("text/plain", "A".repeat(400000)));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void replacementKeepsDocumentIdentityAndVersionsTheExactRetrievedChunks(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var knowledge = service(f);
            String session = DurableStoreTest.bind(f.store).sessionId();
            var original =
                    knowledge.importDocument(
                            session,
                            "guide",
                            "manual://guide",
                            "text/markdown",
                            encoded("# Redis\nRedis original content"));
            assertEquals(
                    original,
                    knowledge.ingest(
                            session, "guide", "manual://guide", "# Redis\nRedis original content"));
            String id = (String) original.get("document_id");
            var oldHit = knowledge.retrieve(session, "Redis", 1, 1000).getFirst();
            assertEquals(1, oldHit.document_revision());
            assertEquals("bm25-v1:700:80", oldHit.index_version());
            var next =
                    knowledge.replace(
                            session,
                            id,
                            1,
                            "guide",
                            "manual://guide",
                            "Java updated content",
                            null,
                            null);
            assertEquals(id, next.get("document_id"));
            assertEquals(2L, next.get("revision"));
            assertEquals(original.get("created_at"), next.get("created_at"));
            assertEquals("text/markdown", next.get("format"));
            assertTrue(knowledge.retrieve(session, "Redis", 1, 1000).isEmpty());
            var hit = knowledge.retrieve(session, "Java", 1, 1000).getFirst();
            assertEquals(2, hit.document_revision());
            assertNotEquals(oldHit.chunk_id(), hit.chunk_id());
            assertEquals(
                    1,
                    oldHit.document_revision(),
                    "an already returned citation retains its original revision");
            assertEquals(
                    next,
                    knowledge.ingest(session, "guide", "manual://guide", "Java updated content"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void staleWritersAndForeignSessionsCannotReplaceRebuildOrResurrectDocuments(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var knowledge = service(f);
            String session = DurableStoreTest.bind(f.store).sessionId(),
                    foreign = DurableStoreTest.bind(f.store).sessionId();
            String id =
                    (String)
                            knowledge
                                    .ingest(session, "guide", "", "Redis source")
                                    .get("document_id");
            assertThrows(
                    KnowledgeService.Missing.class,
                    () -> knowledge.replace(foreign, id, 1, "changed", "", "other", null, null));
            assertThrows(
                    KnowledgeService.Missing.class, () -> knowledge.rebuild(foreign, id, 1, null));
            knowledge.rebuild(session, id, 1, new KnowledgeService.IndexSpec(300, 50));
            assertThrows(
                    KnowledgeService.Conflict.class,
                    () -> knowledge.replace(session, id, 1, "changed", "", "other", null, null));
            assertEquals(
                    "bm25-v1:300:50",
                    knowledge.retrieve(session, "Redis", 1, 100).getFirst().index_version());
            assertThrows(KnowledgeService.Conflict.class, () -> knowledge.delete(session, id, 1L));
            assertTrue(knowledge.delete(session, id, 2L));
            assertThrows(
                    KnowledgeService.Missing.class, () -> knowledge.rebuild(session, id, 2, null));
            assertTrue(knowledge.list(session).isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void onlyOneConcurrentRevisionWins(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = service(f);
            var second = service(f);
            String session = DurableStoreTest.bind(f.store).sessionId();
            String id = (String) first.ingest(session, "guide", "", "Redis old").get("document_id");
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 8; i++) {
                int n = i;
                futures.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        (n % 2 == 0 ? first : second)
                                                .replace(
                                                        session,
                                                        id,
                                                        1,
                                                        "guide",
                                                        "",
                                                        "Redis new " + n,
                                                        null,
                                                        null);
                                        return true;
                                    } catch (KnowledgeService.Conflict expected) {
                                        return false;
                                    }
                                }));
            }
            gate.countDown();
            int winners = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertEquals(2L, first.list(session).getFirst().get("revision"));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_chunk WHERE document_id=?",
                            Integer.class,
                            id));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedIndexWriteRollsBackMetadataDeletionAndNewChunks(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var knowledge = service(f);
            String session = DurableStoreTest.bind(f.store).sessionId();
            var original = knowledge.ingest(session, "guide", "", "Redis old");
            String id = (String) original.get("document_id");
            List<Retriever.Hit> before = knowledge.retrieve(session, "Redis", 10, 8000);
            var broken = spy(f.db);
            doThrow(new DataAccessResourceFailureException("fixture write failure"))
                    .when(broken)
                    .batchUpdate(startsWith("INSERT INTO agent_chunk"), anyList());
            var replacement = new KnowledgeService(broken, f.store, new ObjectMapper());
            assertThrows(
                    DataAccessResourceFailureException.class,
                    () ->
                            replacement.replace(
                                    session, id, 1, "changed", "", "Java new", null, null));
            assertEquals(original, knowledge.list(session).getFirst());
            assertEquals(before, knowledge.retrieve(session, "Redis", 10, 8000));
            assertTrue(knowledge.retrieve(session, "Java", 10, 8000).isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void replacementUsesNetChunkQuotaAndCannotStealAnotherDocumentsFingerprint(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var knowledge = service(f);
            String session = DurableStoreTest.bind(f.store).sessionId();
            String id =
                    (String) knowledge.ingest(session, "guide", "", "Redis old").get("document_id");
            for (int i = 1; i < 32; i++)
                knowledge.ingest(session, "other-" + i, "", "other body " + i);
            var next =
                    knowledge.replace(
                            session, id, 1, "guide", "", "Redis " + "x".repeat(63994), null, null);
            assertEquals(32, knowledge.list(session).size());
            assertEquals(2L, next.get("revision"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            knowledge.rebuild(
                                    session, id, 2, new KnowledgeService.IndexSpec(200, 136)));
            assertEquals(
                    next,
                    knowledge.list(session).stream()
                            .filter(d -> id.equals(d.get("document_id")))
                            .findFirst()
                            .orElseThrow());
            assertThrows(
                    KnowledgeService.Conflict.class,
                    () ->
                            knowledge.replace(
                                    session, id, 2, "other-1", "", "other body 1", null, null));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> knowledge.ingest(session, "new", "", "new document"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void legacyOriginalMustBeExactlyReconstructibleIncludingUnicodeOverlap(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var knowledge = service(f);
            String session = DurableStoreTest.bind(f.store).sessionId();
            String content = "😀汉字Redis".repeat(200);
            String id =
                    (String)
                            knowledge
                                    .ingest(session, "unicode", "manual://fixture", content)
                                    .get("document_id");
            f.db.update("UPDATE agent_document SET original_content=NULL WHERE document_id=?", id);
            knowledge.rebuild(session, id, 1, new KnowledgeService.IndexSpec(400, 40));
            assertEquals(
                    content,
                    f.db.queryForObject(
                            "SELECT original_content FROM agent_document WHERE document_id=?",
                            String.class,
                            id));
            assertTrue(
                    knowledge.retrieve(session, "Redis", 10, 8000).stream()
                            .allMatch(
                                    hit ->
                                            hit.document_revision() == 2
                                                    && hit.index_version()
                                                            .equals("bm25-v1:400:40")));
            String damaged =
                    (String) knowledge.ingest(session, "damaged", "", content).get("document_id");
            f.db.update(
                    "UPDATE agent_document SET original_content=NULL WHERE document_id=?", damaged);
            f.db.update(
                    "UPDATE agent_chunk SET body='corrupt' WHERE document_id=? AND ordinal=1",
                    damaged);
            assertThrows(
                    KnowledgeService.OriginalRequired.class,
                    () -> knowledge.rebuild(session, damaged, 1, null));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT revision FROM agent_document WHERE document_id=?",
                            Integer.class,
                            damaged));
        }
    }
}
