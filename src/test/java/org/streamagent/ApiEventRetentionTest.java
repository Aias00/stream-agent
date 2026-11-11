package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.proto.ServerEvent;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ApiEventRetentionTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static ServerEvent delta(String text) {
        return ServerEvent.newBuilder().setType("text.delta").setText(text).build();
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static void setting(ApiTaskEvents events, String name, Object value) {
        ReflectionTestUtils.setField(events, name, value);
    }

    private static String complete(AgentTaskCommandsTest.Fixture f, String key, int previews) {
        String id = (String) f.submit(key).get("id");
        var run = f.base.store.claim(f.run(id), "events-test", 60000);
        assertNotNull(run);
        for (int i = 0; i < previews; i++)
            assertTrue(f.base.store.output(run, delta("preview " + i)));
        f.base.store.complete(run, "{\"answer\":\"ok\"}");
        assertEquals("COMPLETED", f.tasks.view(f.caller, id, 2).get("status"));
        return id;
    }

    private static void due(AgentTaskCommandsTest.Fixture f, String id) {
        f.base.db.update(
                "UPDATE agent_api_task SET events_expires_at=? WHERE task_id=?",
                f.base.store.now() - 1,
                id);
    }

    private static long count(AgentTaskCommandsTest.Fixture f, String id) {
        return f.base.db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=?", Long.class, id);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void utf8PagesStayBoundedAndResumeEveryCommittedSequence(String backend) throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            setting(f.events, "pageBytes", 4096);
            setting(f.events, "maxFrameBytes", 4096);
            String id = (String) f.submit("utf8").get("id");
            var run = f.base.store.claim(f.run(id), "worker", 60000);
            assertNotNull(run);
            for (int i = 0; i < 5; i++)
                assertTrue(f.base.store.output(run, delta("菜".repeat(900))));
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            var subscription = f.events.open(f.caller, id, null, true, 2);
            try {
                long cursor = 0;
                var sequences = new ArrayList<Long>();
                int pages = 0;
                while (true) {
                    var batch = f.events.read(subscription, cursor);
                    long bytes =
                            batch.events().stream()
                                    .mapToLong(
                                            e ->
                                                    f.access
                                                            .encode(e.data())
                                                            .getBytes(StandardCharsets.UTF_8)
                                                            .length)
                                    .sum();
                    assertTrue(
                            bytes <= 4096,
                            "page budget counts UTF8 bytes, including multibyte text");
                    assertTrue(batch.events().size() <= 64);
                    sequences.addAll(
                            batch.events().stream().map(ApiTaskEvents.Event::sequence).toList());
                    assertTrue(batch.cursor() > cursor);
                    cursor = batch.cursor();
                    pages++;
                    if (batch.terminal()) {
                        assertFalse(batch.hasMore());
                        break;
                    }
                    assertTrue(
                            batch.hasMore(),
                            "byte-limited pages must immediately request remaining history");
                    assertTrue(pages < 10);
                }
                assertTrue(pages > 1);
                assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L), sequences);
            } finally {
                f.events.close(subscription);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void oversizedFramesNeverSkipCursorButHiddenPreviewNeedsNoPayload(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            setting(f.events, "pageBytes", 4096);
            setting(f.events, "maxFrameBytes", 2048);
            String id = (String) f.submit("oversized").get("id");
            var run = f.base.store.claim(f.run(id), "worker", 60000);
            assertNotNull(run);
            assertTrue(f.base.store.output(run, delta("菜".repeat(1000))));
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            var preview = f.events.open(f.caller, id, null, true, 2);
            try {
                var accepted = f.events.read(preview, 0);
                assertEquals(2, accepted.cursor());
                assertTrue(accepted.hasMore());
                var failure =
                        assertThrows(
                                ApiProblem.class, () -> f.events.read(preview, accepted.cursor()));
                assertEquals(413, failure.status);
                assertEquals("EVENT_FRAME_TOO_LARGE", failure.code);
                assertEquals(4, count(f, id), "read errors cannot mutate or drop journal entries");
            } finally {
                f.events.close(preview);
            }
            var hidden = f.events.open(f.caller, id, null, false, 2);
            try {
                var batch = f.events.read(hidden, 0);
                assertEquals(4, batch.cursor());
                assertTrue(batch.terminal());
                assertEquals(
                        List.of(1L, 2L, 4L),
                        batch.events().stream().map(ApiTaskEvents.Event::sequence).toList());
            } finally {
                f.events.close(hidden);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void terminalCleanupIsBoundedResumableAndPreservesResultsCommandsAndNativeAudit(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            setting(f.events, "cleanupBatch", 2);
            String id = complete(f, "retained", 2), active = (String) f.submit("active").get("id");
            long finished =
                    f.base.db.queryForObject(
                            "SELECT finished_at FROM agent_run WHERE run_id=?",
                            Long.class,
                            f.run(id));
            var original = f.tasks.view(f.caller, id, 2);
            assertEquals(finished + 604800000L, number(original.get("events_expires_at")));
            f.tasks.cancel(f.caller, id, number(original.get("revision")), "already-completed", 2);
            long nativeEvents =
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_event", Long.class);
            var slow = f.events.open(f.caller, id, null, true, 2);
            due(f, id);
            due(f, active);
            try {
                assertEquals(2, f.events.cleanup());
                assertEquals(3, count(f, id));
                assertEquals(1, count(f, active), "active task history is never trimmed");
                assertEquals("3", f.tasks.view(f.caller, id, 2).get("min_retained_sequence"));
                var gone =
                        assertThrows(
                                ApiProblem.class, () -> f.events.open(f.caller, id, null, true, 2));
                assertEquals(410, gone.status);
                assertEquals("EVENT_HISTORY_EXPIRED", gone.code);
                assertEquals(
                        "EVENT_HISTORY_EXPIRED",
                        assertThrows(ApiProblem.class, () -> f.events.read(slow, 0)).code,
                        "a slow subscription does not pin expired history");
                var retained = f.events.open(f.caller, id, id + ":2", true, 2);
                try {
                    var batch = f.events.read(retained, 2);
                    assertEquals(
                            List.of(3L, 4L, 5L),
                            batch.events().stream().map(ApiTaskEvents.Event::sequence).toList());
                    assertTrue(batch.terminal());
                } finally {
                    f.events.close(retained);
                }
                assertEquals(2, f.events.cleanup());
                assertEquals(1, f.events.cleanup());
                assertEquals(0, count(f, id));
                var view = f.tasks.view(f.caller, id, 2);
                assertEquals("6", view.get("min_retained_sequence"));
                assertEquals("5", view.get("event_sequence"));
                var tail = f.events.open(f.caller, id, (String) view.get("last_event_id"), true, 2);
                try {
                    var batch = f.events.read(tail, 5);
                    assertTrue(batch.terminal());
                    assertTrue(batch.events().isEmpty());
                    assertNotNull(batch.snapshot().get("result"));
                } finally {
                    f.events.close(tail);
                }
                assertEquals("VALIDATED", f.tasks.result(f.caller, id, 2).get("validation"));
                assertEquals(id, f.submit("retained").get("id"));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_command WHERE task_id=?",
                                Integer.class,
                                id));
                assertEquals(
                        nativeEvents,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_event", Long.class));
                assertNull(view.get("task_expires_at"));
                assertNull(view.get("idempotency_expires_at"));
            } finally {
                f.events.close(slow);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void historicalJournalsGetGraceAndV1RequiresExplicitRetentionOptIn(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "historical", 0);
            String legacy = (String) f.tasks.submit(f.caller, "legacy", f.request()).get("id");
            var run = f.base.store.claim(f.run(legacy), "worker", 60000);
            assertNotNull(run);
            f.base.store.complete(run, "{\"answer\":\"old\"}");
            f.base.db.update(
                    "UPDATE agent_api_task SET events_expires_at=NULL WHERE task_id=?", id);
            f.base.db.update(
                    "UPDATE agent_run SET finished_at=1 WHERE run_id IN (?,?)",
                    f.run(id),
                    f.run(legacy));
            long before = f.base.store.now();
            assertEquals(0, f.events.cleanup());
            long expiry =
                    f.base.db.queryForObject(
                            "SELECT events_expires_at FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            id);
            assertTrue(expiry >= before + 604800000L);
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT events_expires_at FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            legacy));
            assertEquals(3, count(f, id));
            assertEquals(3, count(f, legacy));
            setting(f.events, "v1RetentionMs", 2000L);
            long optIn = f.base.store.now();
            assertEquals(0, f.events.cleanup());
            assertTrue(
                    f.base.db.queryForObject(
                                    "SELECT events_expires_at FROM agent_api_task WHERE task_id=?",
                                    Long.class,
                                    legacy)
                            >= optIn + 2000);
            setting(f.events, "retentionMs", 0L);
            due(f, id);
            due(f, legacy);
            assertEquals(3, f.events.cleanup());
            assertEquals(3, count(f, id), "zero pauses previously scheduled cleanup");
            assertEquals(0, count(f, legacy));
            assertEquals(
                    "EVENT_HISTORY_EXPIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(f.caller, legacy, null, true))
                            .code);
            assertEquals("VALIDATED", f.tasks.result(f.caller, legacy).get("validation"));
            assertEquals(0, f.events.cleanup());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentWorkersSerializeFloorWithDeletesAndSkipLockedTasks(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = complete(f, "concurrent", 4);
            due(f, id);
            setting(f.events, "cleanupBatch", 2);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            var governance =
                    (TenantGovernance) ReflectionTestUtils.getField(f.events, "governance");
            var other =
                    new ApiTaskEvents(f.access, f.tasks, f.base.db, f.base.store, tx, governance);
            setting(other, "cleanupBatch", 2);
            try {
                f.base.store.transaction(
                        () -> {
                            f.base.db.queryForList(
                                    "SELECT task_id FROM agent_api_task WHERE task_id=? FOR UPDATE",
                                    id);
                            try {
                                assertEquals(
                                        0,
                                        executor.submit(other::cleanup).get(5, TimeUnit.SECONDS));
                            } catch (Exception failure) {
                                throw new RuntimeException(failure);
                            }
                            return null;
                        });
                var gate = new CountDownLatch(1);
                var a =
                        executor.submit(
                                () -> {
                                    gate.await();
                                    return f.events.cleanup();
                                });
                var b =
                        executor.submit(
                                () -> {
                                    gate.await();
                                    return other.cleanup();
                                });
                gate.countDown();
                int deleted = a.get(10, TimeUnit.SECONDS) + b.get(10, TimeUnit.SECONDS);
                assertTrue(deleted >= 2 && deleted <= 4);
                assertEquals(7 - deleted, count(f, id));
                assertEquals(
                        deleted,
                        f.base.db.queryForObject(
                                "SELECT event_floor FROM agent_api_task WHERE task_id=?",
                                Integer.class,
                                id));
                while (count(f, id) > 0) assertTrue(f.events.cleanup() > 0);
                assertEquals(
                        7,
                        f.base.db.queryForObject(
                                "SELECT event_floor FROM agent_api_task WHERE task_id=?",
                                Integer.class,
                                id));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT events_pruned FROM agent_api_task WHERE task_id=?",
                                Integer.class,
                                id));
                assertEquals(0, other.cleanup());
            } finally {
                other.notifications().close();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v40MigrationPreservesV39JournalWithoutRetroactiveExpiry(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("39")
                            .load();
            old.clean();
            old.migrate();
            // Use historical SQL, never the current runtime writer against an old schema.
            f.db.update(
                    "INSERT INTO"
                        + " agent_session(session_id,token_hash,client_stream_id,created_at,execution_kind)"
                        + " VALUES('session','hash','stream',1,'API')");
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,created_at,updated_at,finished_at)"
                        + " VALUES('run','session','command','COMPLETED','{}','{}',1,2,2)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES('app','App','test',TRUE,1,'[]','[]',16,4,100,10000,120,1,1)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_key(key_id,client_id,secret_hash,scopes_json,expires_at,created_at)"
                        + " VALUES('key','app','hash','[]',9999999999999,1)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_task(task_id,client_id,key_id,idempotency_hash,request_hash,capability_id,capability_version,session_id,run_id,definition_json,business_reference_json,result_status,result_json,deadline,created_at,event_seq,protocol_version,revision)"
                        + " VALUES('task','app','key','idem','request','cap','1','session','run','{}','{}','VALIDATED','{}',1000,1,1,2,3)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_task_event(task_id,event_seq,event_type,data_json,created_at)"
                        + " VALUES('task',1,'task.completed','{\"legacy\":true}',2)");
            var current = Flyway.configure().dataSource(f.db.getDataSource()).load();
            int pending = current.info().pending().length;
            var result = current.migrate();
            assertTrue(pending >= 1);
            assertEquals(pending, result.migrationsExecuted);
            var row =
                    f.db.queryForMap(
                            "SELECT"
                                + " event_floor,events_expires_at,events_pruned,result_json,idempotency_hash"
                                + " FROM agent_api_task WHERE task_id='task'");
            assertEquals(0, number(row.get("event_floor")));
            assertNull(row.get("events_expires_at"));
            assertEquals(0, number(row.get("events_pruned")));
            assertEquals("idem", row.get("idempotency_hash"));
            assertEquals(
                    "{}",
                    f.db.queryForObject(
                            "SELECT result_json FROM agent_api_task WHERE task_id='task'",
                            String.class));
            assertEquals(
                    "{\"legacy\":true}",
                    f.db.queryForObject(
                            "SELECT data_json FROM agent_api_task_event WHERE task_id='task' AND"
                                    + " event_seq=1",
                            String.class));
        }
    }
}
