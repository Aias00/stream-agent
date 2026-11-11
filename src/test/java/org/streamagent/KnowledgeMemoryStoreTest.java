package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.context.TextTerms;

import java.util.*;
import java.util.stream.Stream;

class KnowledgeMemoryStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void scopedBm25IdempotentIngestionAndMemoryLifecycle(String backend) {
        try (var fixture = new DurableStoreTest.Fixture(backend)) {
            var store = fixture.store;
            String first = DurableStoreTest.bind(store).sessionId(),
                    second = DurableStoreTest.bind(store).sessionId();
            var knowledge = new KnowledgeService(fixture.db, store, new ObjectMapper());
            var redis =
                    knowledge.ingest(
                            first,
                            "Redis 可靠消息",
                            "manual://redis",
                            "Redis Streams 保存近期消息。客户端断线重连后按游标恢复文字，消息重放以数据库为准。");
            assertEquals(
                    redis,
                    knowledge.ingest(
                            first,
                            "Redis 可靠消息",
                            "manual://redis",
                            "Redis Streams 保存近期消息。客户端断线重连后按游标恢复文字，消息重放以数据库为准。"));
            var java =
                    knowledge.ingest(
                            first,
                            "Java",
                            "manual://java",
                            "Java virtual threads use lightweight scheduling for blocking I/O"
                                    + " workloads.");
            var foreign =
                    knowledge.ingest(
                            second,
                            "private",
                            "private://secret",
                            "Redis Streams SECRET_OTHER_SESSION");
            assertEquals(
                    redis.get("document_id"),
                    knowledge.retrieve(first, "Redis 断线重连消息", 2, 1000).getFirst().document_id());
            assertEquals(
                    java.get("document_id"),
                    knowledge.retrieve(first, "virtual threads", 2, 1000).getFirst().document_id());
            assertTrue(
                    knowledge.retrieve(first, "Redis", 10, 1000).stream()
                            .noneMatch(h -> h.document_id().equals(foreign.get("document_id"))));
            assertFalse(knowledge.delete(first, (String) foreign.get("document_id")));
            assertEquals(1, knowledge.list(second).size());
            var limited = knowledge.retrieve(first, "Redis", 1, 5);
            assertTrue(limited.stream().mapToInt(h -> TextTerms.characters(h.text())).sum() <= 5);
            knowledge.ingest(first, "emoji", "", "😀".repeat(800) + "Redis");
            assertTrue(
                    knowledge.retrieve(first, "Redis", 10, 1000).stream()
                            .allMatch(
                                    h ->
                                            h.text()
                                                    .codePoints()
                                                    .noneMatch(c -> c >= 0xD800 && c <= 0xDFFF)));
            var memory = new MemoryService(fixture.db, store, new DeploymentSettings("all"));
            var original = memory.put(first, "preference", "回答使用中文", 0.9, 0L);
            var updated = memory.put(first, "preference", "回答使用简体中文", 0.8, 60L);
            assertEquals(original.memory_id(), updated.memory_id());
            assertEquals(2, updated.version());
            assertTrue(updated.expires_at() > 0);
            assertTrue(memory.list(second).isEmpty());
            assertFalse(memory.delete(second, "preference"));
            var reopened = new MemoryService(fixture.db, store, new DeploymentSettings("worker"));
            assertEquals(updated, reopened.list(first).getFirst());
            fixture.db.update(
                    "UPDATE agent_memory SET expires_at=? WHERE memory_id=?",
                    store.now() - 1,
                    updated.memory_id());
            assertTrue(memory.list(first).isEmpty());
            reopened.pruneExpired();
            assertEquals(
                    0,
                    fixture.db.queryForObject("SELECT COUNT(*) FROM agent_memory", Integer.class));
            assertThrows(
                    IllegalArgumentException.class, () -> memory.put(first, "bad", "x", 2.0, 0L));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> knowledge.ingest(first, "too big", "", "a".repeat(64001)));
            assertTrue(knowledge.delete(first, (String) redis.get("document_id")));
            assertTrue(
                    knowledge.retrieve(first, "断线重连消息", 10, 1000).stream()
                            .noneMatch(h -> h.document_id().equals(redis.get("document_id"))));
        }
    }
}
