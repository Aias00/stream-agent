package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.TextTerms;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

class KnowledgeIndexMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void migrationPreservesLegacyCitationsAndOnlyAddsKnownMetadata(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("55")
                            .load();
            old.clean();
            old.migrate();
            String session = DurableStoreTest.bind(f.store).sessionId(),
                    document = UUID.randomUUID().toString(),
                    chunk = UUID.randomUUID().toString();
            String content = "Redis legacy guide";
            long at = f.store.now();
            f.db.update(
                    "INSERT INTO"
                        + " agent_document(document_id,session_id,fingerprint,title,source,created_at)"
                        + " VALUES(?,?,?,?,?,?)",
                    document,
                    session,
                    TextTerms.hash(f.store.json(List.of("guide", "manual://fixture", content))),
                    "guide",
                    "manual://fixture",
                    at);
            var terms = TextTerms.frequencies(content);
            f.db.update(
                    "INSERT INTO"
                        + " agent_chunk(chunk_id,document_id,session_id,ordinal,body,term_frequencies,token_count)"
                        + " VALUES(?,?,?,?,?,?,?)",
                    chunk,
                    document,
                    session,
                    0,
                    content,
                    f.store.json(terms),
                    terms.values().stream().mapToInt(Integer::intValue).sum());
            var before = f.db.queryForMap("SELECT * FROM agent_chunk WHERE chunk_id=?", chunk);
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("57").load();
            upgrade.migrate();
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(
                    before, f.db.queryForMap("SELECT * FROM agent_chunk WHERE chunk_id=?", chunk));
            assertNull(
                    f.db.queryForObject(
                            "SELECT original_content FROM agent_document WHERE document_id=?",
                            String.class,
                            document));
            var knowledge = new KnowledgeService(f.db, f.store, new ObjectMapper());
            var metadata = knowledge.list(session).getFirst();
            assertEquals(1L, metadata.get("revision"));
            assertEquals(at, metadata.get("created_at"));
            assertEquals(at, metadata.get("updated_at"));
            assertEquals(
                    chunk, knowledge.retrieve(session, "Redis", 1, 1000).getFirst().chunk_id());
            knowledge.rebuild(session, document, 1, null);
            assertEquals(
                    content,
                    f.db.queryForObject(
                            "SELECT original_content FROM agent_document WHERE document_id=?",
                            String.class,
                            document));
            assertNotEquals(
                    chunk, knowledge.retrieve(session, "Redis", 1, 1000).getFirst().chunk_id());
        }
    }
}
