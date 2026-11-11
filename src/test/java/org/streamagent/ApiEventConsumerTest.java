package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ApiEventConsumerTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static String complete(AgentTaskCommandsTest.Fixture f, String key) {
        String id = (String) f.submit(key).get("id");
        var run = f.base.store.claim(f.run(id), "consumer-test", 60000);
        assertNotNull(run);
        assertTrue(
                f.base.store.output(
                        run,
                        ServerEvent.newBuilder().setType("text.delta").setText("preview").build()));
        f.base.store.complete(run, "{\"answer\":\"ok\"}");
        return id;
    }

    private static ApiTaskEvents.Subscription open(
            AgentTaskCommandsTest.Fixture f, String id, String consumer) {
        return f.events.open(f.caller, id, null, true, 2, consumer);
    }

    private static void offered(AgentTaskCommandsTest.Fixture f, String id, String consumer) {
        var sub = open(f, id, consumer);
        try {
            f.events.read(sub, sub.cursor());
        } finally {
            f.events.close(sub);
        }
    }

    private static long count(AgentTaskCommandsTest.Fixture f, String id) {
        return f.base.db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=?", Long.class, id);
    }

    private static void due(AgentTaskCommandsTest.Fixture f, String id) {
        f.base.db.update("UPDATE agent_api_task SET events_expires_at=1 WHERE task_id=?", id);
    }

    private static ApiTaskEvents fresh(AgentTaskCommandsTest.Fixture f) {
        return new ApiTaskEvents(
                f.access,
                f.tasks,
                f.base.db,
                f.base.store,
                new TransactionTemplate(
                        new DataSourceTransactionManager(f.base.db.getDataSource())),
                (TenantGovernance) ReflectionTestUtils.getField(f.events, "governance"));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sentEventsNeverBecomeBusinessAckAndReconnectCannotSkipUnacknowledgedEvents(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "ack-replay");
            offered(f, id, "food");
            assertEquals("0", f.events.consumer(f.caller, id, "food", 2).get("last_ack_seq"));
            assertEquals("4", f.events.consumer(f.caller, id, "food", 2).get("delivered_seq"));
            var sub = f.events.open(f.caller, id, id + ":4", true, 2, "food");
            try {
                assertEquals(0, sub.cursor());
                assertEquals(
                        List.of(1L, 2L, 3L, 4L),
                        f.events.read(sub, 0).events().stream()
                                .map(ApiTaskEvents.Event::sequence)
                                .toList());
            } finally {
                f.events.close(sub);
            }
            f.events.ack(f.caller, id, "food", id + ":2", 2);
            var next = f.events.open(f.caller, id, id + ":4", true, 2, "food");
            try {
                assertEquals(2, next.cursor());
                assertEquals(
                        List.of(3L, 4L),
                        f.events.read(next, 2).events().stream()
                                .map(ApiTaskEvents.Event::sequence)
                                .toList());
            } finally {
                f.events.close(next);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void ackPersistsAcrossGatewayReplacementAndKeyRotationAndDuplicateAckIsMonotone(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "durable");
            offered(f, id, "food");
            f.events.ack(f.caller, id, "food", id + ":3", 2);
            var caller = f.access.authenticate(f.key("service-client").apiKey(), "tasks:read");
            f.access.revoke("service-client", f.caller.keyId(), "test");
            var other = fresh(f);
            try {
                assertEquals("3", other.ack(caller, id, "food", id + ":3", 2).get("last_ack_seq"));
                assertEquals("3", other.ack(caller, id, "food", id + ":1", 2).get("last_ack_seq"));
                var next = other.open(caller, id, null, true, 2, "food");
                try {
                    assertEquals(3, next.cursor());
                    assertEquals("task.completed", other.read(next, 3).events().getFirst().type());
                } finally {
                    other.close(next);
                }
                assertEquals(
                        401,
                        assertThrows(
                                        ApiProblem.class,
                                        () -> other.ack(f.caller, id, "food", id + ":4", 2))
                                .status);
            } finally {
                other.notifications().close();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void acksRequireOwnershipScopeMatchingProtocolAndAnOfferedSequence(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "validation");
            var sub = open(f, id, "food");
            f.events.close(sub);
            assertEquals(
                    "INVALID_EVENT_ACK",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.ack(f.caller, id, "food", id + ":1", 2))
                            .code);
            offered(f, id, "food");
            for (String value :
                    Arrays.asList(
                            null,
                            "",
                            id + ":0",
                            id + ":-1",
                            id + ":5",
                            id + ":9223372036854775808",
                            UUID.randomUUID() + ":1"))
                assertEquals(
                        "INVALID_EVENT_ACK",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.events.ack(f.caller, id, "food", value, 2))
                                .code);
            f.client("foreign");
            var foreign = f.access.authenticate(f.key("foreign").apiKey(), "tasks:read");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.ack(foreign, id, "food", id + ":1", 2))
                            .status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.events.consumer(foreign, id, "food", 2))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.ack(f.caller, id, "food", id + ":1", 1))
                            .status);
            var key =
                    f.access.issue(
                            "service-client",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), System.currentTimeMillis() + 60000),
                            "test");
            var narrow = f.access.authenticate(key.apiKey(), "tasks:create");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.ack(narrow, id, "food", id + ":1", 2))
                            .status);
            assertEquals(
                    "CONSUMER_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.consumer(f.caller, id, "missing", 2))
                            .code);
            assertEquals("0", f.events.consumer(f.caller, id, "food", 2).get("last_ack_seq"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void consumerNamesAndProjectionAreStableAndRegistrationIsBounded(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "options");
            for (String name : List.of("", "Food", " food", "food/worker", "a".repeat(65)))
                assertEquals(
                        "INVALID_CONSUMER_ID",
                        assertThrows(ApiProblem.class, () -> open(f, id, name)).code);
            offered(f, id, "food");
            assertEquals(
                    "CONSUMER_OPTIONS_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(f.caller, id, null, false, 2, "food"))
                            .code);
            for (int i = 1; i < 16; i++) {
                var sub = open(f, id, "worker-" + i);
                f.events.close(sub);
            }
            assertEquals(
                    "CONSUMER_LIMITED",
                    assertThrows(ApiProblem.class, () -> open(f, id, "overflow")).code);
            assertEquals(
                    16,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_event_consumer WHERE task_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void retentionWaitsForEveryConsumerEvenWhenAllConnectionsHaveClosed(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "retention");
            offered(f, id, "food");
            offered(f, id, "audit");
            due(f, id);
            f.events.ack(f.caller, id, "food", id + ":4", 2);
            assertEquals(0, f.events.cleanup());
            assertEquals(4, count(f, id));
            f.events.ack(f.caller, id, "audit", id + ":2", 2);
            assertEquals(2, f.events.cleanup());
            assertEquals(2, count(f, id));
            assertEquals(
                    "3", f.events.consumer(f.caller, id, "audit", 2).get("min_retained_sequence"));
            assertEquals(
                    "EVENT_HISTORY_EXPIRED",
                    assertThrows(ApiProblem.class, () -> open(f, id, "late-consumer")).code);
            // A stale transport cursor cannot override the authoritative ACK, even after cleanup.
            var sub = f.events.open(f.caller, id, id + ":1", true, 2, "audit");
            try {
                assertEquals(2, sub.cursor());
                assertEquals(
                        List.of(3L, 4L),
                        f.events.read(sub, 2).events().stream()
                                .map(ApiTaskEvents.Event::sequence)
                                .toList());
            } finally {
                f.events.close(sub);
            }
            f.events.ack(f.caller, id, "audit", id + ":4", 2);
            assertEquals(2, f.events.cleanup());
            assertEquals(0, count(f, id));
            assertEquals(
                    "4", f.events.ack(f.caller, id, "audit", id + ":2", 2).get("last_ack_seq"));
            var tail = open(f, id, "audit");
            try {
                assertTrue(f.events.read(tail, 4).terminal());
            } finally {
                f.events.close(tail);
            }
            assertEquals("VALIDATED", f.tasks.result(f.caller, id, 2).get("validation"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void anotherConnectionAckAndCleanupDoNotBreakAnOlderConsumerStream(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "parallel-reader");
            var slow = open(f, id, "food");
            try {
                offered(f, id, "food");
                f.events.ack(f.caller, id, "food", id + ":4", 2);
                due(f, id);
                assertEquals(4, f.events.cleanup());
                var batch = f.events.read(slow, 0);
                assertTrue(batch.terminal());
                assertTrue(batch.events().isEmpty());
                assertEquals(4, batch.cursor());
            } finally {
                f.events.close(slow);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentAcknowledgementsNeverRegressAndRollbackDoesNotPersistAck(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = complete(f, "concurrent");
            offered(f, id, "food");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.events.ack(f.caller, id, "food", id + ":4", 2);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals("0", f.events.consumer(f.caller, id, "food", 2).get("last_ack_seq"));
            var futures = new ArrayList<Future<?>>();
            var gate = new CountDownLatch(1);
            for (int i = 1; i <= 12; i++) {
                int sequence = 1 + i % 4;
                futures.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    return f.events.ack(
                                            f.caller, id, "food", id + ":" + sequence, 2);
                                }));
            }
            gate.countDown();
            for (var result : futures) result.get(10, TimeUnit.SECONDS);
            assertEquals("4", f.events.consumer(f.caller, id, "food", 2).get("last_ack_seq"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void blockedJournalsDoNotStarveOtherExpiredTasks(String backend) throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            for (int i = 0; i < 17; i++) {
                String id = complete(f, "blocked-" + i);
                offered(f, id, "food");
                due(f, id);
            }
            String ready = complete(f, "ready");
            due(f, ready);
            assertEquals(4, f.events.cleanup());
            assertEquals(0, count(f, ready));
            assertEquals(
                    68,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void filteredPreviewsLeaveIntentionalGapsButFinalAckCoversTheProjection(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f, "filtered");
            var sub = f.events.open(f.caller, id, null, false, 2, "food");
            try {
                assertEquals(
                        List.of(1L, 2L, 4L),
                        f.events.read(sub, 0).events().stream()
                                .map(ApiTaskEvents.Event::sequence)
                                .toList());
            } finally {
                f.events.close(sub);
            }
            assertEquals("4", f.events.ack(f.caller, id, "food", id + ":4", 2).get("last_ack_seq"));
            due(f, id);
            assertEquals(4, f.events.cleanup());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void legacyTasksCanOptInWhileOrdinaryCursorSubscriptionsRemainUnchanged(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = (String) f.tasks.submit(f.caller, "legacy-ack", f.request()).get("id");
            var sub = f.events.open(f.caller, id, null, false, 1, "food");
            try {
                assertEquals(1, f.events.read(sub, 0).events().size());
            } finally {
                f.events.close(sub);
            }
            assertEquals("1", f.events.ack(f.caller, id, "food", id + ":1", 1).get("last_ack_seq"));
            var ordinary = f.events.open(f.caller, id, null, false);
            try {
                assertEquals(0, ordinary.cursor());
                assertEquals(1, f.events.read(ordinary, 0).events().size());
            } finally {
                f.events.close(ordinary);
            }
        }
    }
}
