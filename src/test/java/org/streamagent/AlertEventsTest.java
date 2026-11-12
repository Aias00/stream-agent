package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.*;
import org.streamagent.worker.execution.AlertEventMaintenance;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class AlertEventsTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static AlertSettings settings() {
        return new AlertSettings("", false, 262144, 100, 30, 2);
    }

    static AlertEvents events(DurableStoreTest.Fixture f) {
        return new AlertEvents(
                f.db,
                new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource())),
                settings());
    }

    static ObjectNode payload(String fingerprint, String status, long startsAt, String notify) {
        var root = JSON.createObjectNode();
        root.put("version", "4")
                .put("status", status)
                .put("receiver", "platform-record")
                .put("groupKey", "{}:{alertname=AgentTaskFailures}")
                .put("externalURL", "http://localhost:9093");
        root.putObject("groupLabels");
        root.putObject("commonLabels");
        root.putObject("commonAnnotations");
        var alert = root.putArray("alerts").addObject();
        alert.put("status", status)
                .put("fingerprint", fingerprint)
                .put("startsAt", Instant.ofEpochMilli(startsAt).toString())
                .put(
                        "endsAt",
                        status.equals("resolved")
                                ? Instant.ofEpochMilli(startsAt + 60000).toString()
                                : "0001-01-01T00:00:00Z")
                .put("generatorURL", "http://localhost:9090");
        alert.putObject("labels")
                .put("alertname", "AgentTaskFailures")
                .put("severity", "warning")
                .put("notify", notify)
                .put("client_id", "example-app")
                .put("secret", "must-never-store");
        alert.putObject("annotations")
                .put("summary", "Execution errors")
                .put("summary_zh", "执行出现错误，系统按恢复策略处理。")
                .put("description", "Inspect task evidence")
                .put("secret", "must-never-store");
        return root;
    }

    static byte[] raw(ObjectNode payload) {
        return payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void repeatsResolveOneEpisodeAndLateFiringCannotReopenIt(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var events = events(f);
            long start = System.currentTimeMillis() - 120000;
            var firing = raw(payload("0123456789abcdef", "firing", start, "record"));
            events.ingest(firing);
            var first = events.list("all", "all", "", "", "", 10).items().getFirst();
            events.ingest(firing);
            events.ingest(raw(payload("0123456789abcdef", "resolved", start, "record")));
            events.ingest(firing);
            events.ingest(raw(payload("0123456789abcdef", "resolved", start, "record")));
            var rows = events.list("all", "all", "", "", "", 10).items();
            assertEquals(1, rows.size());
            var end = rows.getFirst();
            assertEquals(first.id(), end.id());
            assertEquals(first.receivedAt(), end.receivedAt());
            assertEquals("resolved", end.status());
            assertEquals(start + 60000, end.endsAt());
            assertEquals("record", end.notification());
            assertFalse(end.summaryZh().isEmpty());
            assertEquals(
                    Set.of("alertname", "severity", "notify", "client_id"), end.labels().keySet());
            assertFalse(
                    f.db.queryForMap("SELECT * FROM agent_alert_event")
                            .toString()
                            .contains("must-never-store"));
            events.ingest(raw(payload("0123456789abcdef", "firing", start + 120000, "record")));
            assertEquals(2, events.list("all", "all", "", "", "", 10).items().size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void resolvedFirstAndConcurrentRetriesAreIdempotent(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var events = events(f);
            long start = System.currentTimeMillis() - 120000;
            var resolved = raw(payload("0123456789abcdef", "resolved", start, "human"));
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> events.ingest(resolved)));
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
            events.ingest(raw(payload("0123456789abcdef", "firing", start, "human")));
            assertEquals(0, events.list("all", "firing", "", "", "", 10).items().size());
            assertEquals(1, events.list("human", "resolved", "", "", "", 10).items().size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void validatesWholeDeliveryAndStrictJsonAndBounds(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var events = events(f);
            long start = System.currentTimeMillis();
            var body = payload("0123456789abcdef", "firing", start, "record");
            var alerts = (com.fasterxml.jackson.databind.node.ArrayNode) body.get("alerts");
            alerts.add(alerts.get(0).deepCopy());
            ((ObjectNode) alerts.get(1)).put("status", "bogus");
            assertThrows(IllegalArgumentException.class, () -> events.ingest(raw(body)));
            assertEquals(0, events.list("all", "all", "", "", "", 10).items().size());
            for (String invalid :
                    List.of("{} {}", "{\"version\":\"4\",\"version\":\"4\"}", "[]", "null", ""))
                assertThrows(
                        IllegalArgumentException.class, () -> events.ingest(invalid.getBytes()));
            var tooMany = payload("0123456789abcdef", "firing", start, "record");
            for (int i = 0; i < 100; i++)
                ((com.fasterxml.jackson.databind.node.ArrayNode) tooMany.get("alerts"))
                        .add(tooMany.get("alerts").get(0).deepCopy());
            assertThrows(IllegalArgumentException.class, () -> events.ingest(raw(tooMany)));
            assertThrows(IllegalArgumentException.class, () -> events.ingest(new byte[262145]));
            var labels = payload("0123456789abcdef", "firing", start, "record");
            ((ObjectNode) labels.at("/alerts/0/labels")).put("client_id", "x".repeat(513));
            assertThrows(IllegalArgumentException.class, () -> events.ingest(raw(labels)));
            var escaped = payload("0123456789abcdef", "firing", start, "record");
            for (String key : List.of("client_id", "job", "instance", "job_key", "state"))
                ((ObjectNode) escaped.at("/alerts/0/labels")).put(key, "\u0000".repeat(512));
            assertThrows(IllegalArgumentException.class, () -> events.ingest(raw(escaped)));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unknownFieldsIgnoredAndAnnotationsBoundedAndMissingNotifyStoredAsNone(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var events = events(f);
            var body = payload("0123456789abcdef", "firing", System.currentTimeMillis(), "record");
            body.putObject("futureField").put("ignored", true);
            ((ObjectNode) body.at("/alerts/0/labels")).remove("notify");
            ((ObjectNode) body.at("/alerts/0/labels")).put("instance", "");
            ((ObjectNode) body.at("/alerts/0/annotations")).put("description", "x".repeat(5000));
            events.ingest(raw(body));
            var result = events.list("all", "all", "", "", "", 10).items().getFirst();
            assertEquals("none", result.notification());
            assertEquals(4096, result.description().length());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cursorUsesStableReceivedTimeAndIdEvenWhenEpisodeResolvesOrNewRowsArrive(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var events = events(f);
            long start = System.currentTimeMillis() - 600000;
            for (int i = 0; i < 5; i++)
                events.ingest(
                        raw(
                                payload(
                                        String.format("%016x", i),
                                        "firing",
                                        start + i,
                                        i % 2 == 0 ? "human" : "record")));
            f.db.update("UPDATE agent_alert_event SET received_at=?", start);
            var page = events.list("all", "all", "", "", "", 2);
            assertNotNull(page.nextCursor());
            var first = page.items().getFirst();
            events.ingest(raw(payload(first.fingerprint(), "resolved", first.startsAt(), "human")));
            events.ingest(raw(payload("aaaaaaaaaaaaaaaa", "firing", start, "record")));
            Set<String> ids = new HashSet<>();
            page.items().forEach(e -> ids.add(e.id()));
            while (page.nextCursor() != null) {
                page = events.list("all", "all", "", "", page.nextCursor(), 2);
                for (var e : page.items()) assertTrue(ids.add(e.id()));
            }
            assertEquals(5, ids.size());
            assertEquals(
                    first.notification().equals("record") ? 2 : 3,
                    events.list("record", "firing", "AgentTaskFailures", "", "", 100)
                            .items()
                            .size());
            assertTrue(events.list("all", "all", "Missing", "", "", 10).items().isEmpty());
            assertTrue(
                    events.list("all", "all", "", Instant.now().plusSeconds(1).toString(), "", 10)
                            .items()
                            .isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> events.list("none", "all", "", "", "", 10));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> events.list("all", "bad", "", "", "", 10));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> events.list("all", "all", "", "invalid", "", 10));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> events.list("all", "all", "", "", "garbage", 10));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void summaryCountsEpisodesByStartAndCurrentStatus(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var events = events(f);
            long now = f.store.now();
            events.ingest(raw(payload("0000000000000001", "firing", now - 10000, "human")));
            events.ingest(
                    raw(payload("0000000000000002", "resolved", now - 2 * 86400000, "record")));
            events.ingest(raw(payload("0000000000000003", "firing", now - 8 * 86400000, "record")));
            events.ingest(
                    raw(payload("0000000000000004", "resolved", now - 8 * 86400000, "record")));
            var count = events.summary().items().getFirst();
            assertEquals(1, count.last24h());
            assertEquals(2, count.last7d());
            assertEquals(2, count.currentlyFiring());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void workerRetentionDeletesAtMostOneBatchAndPreservesRecentReceipts(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var events = events(f);
            long now = f.store.now();
            for (int i = 0; i < 5; i++)
                events.ingest(
                        raw(
                                payload(
                                        String.format("%016x", i),
                                        "firing",
                                        now - 31 * 86400000L,
                                        "record")));
            f.db.update(
                    "UPDATE agent_alert_event SET received_at=? WHERE fingerprint<>?",
                    now - 31 * 86400000L,
                    "0000000000000004");
            var maintenance = new AlertEventMaintenance(events);
            maintenance.cleanup();
            assertEquals(3, events.list("all", "all", "", "", "", 10).items().size());
            maintenance.cleanup();
            assertEquals(1, events.list("all", "all", "", "", "", 10).items().size());
            assertEquals(0, events.cleanup());
        }
    }
}
