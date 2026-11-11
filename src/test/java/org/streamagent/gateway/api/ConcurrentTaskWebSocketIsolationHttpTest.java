package org.streamagent.gateway.api;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Real HTTP admission, database journal and WebSockets. The fixture drives claimed Runs directly;
 * model/tool concurrency is exercised separately by ConcurrentTaskIsolationHttpTest.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.admin.console-enabled=false",
            "agent.models.mode=fake",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "management.otlp.tracing.export.enabled=false",
            "spring.datasource.url=jdbc:h2:mem:concurrent-task-websocket;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConcurrentTaskWebSocketIsolationHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int TASKS = 6;
    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired JdbcTemplate db;
    @Autowired DurableStore store;
    @MockitoBean RunWorker worker;

    record Task(String id, String marker, DurableStore.Run run) {}

    private String route(String id) {
        return "/api/v1/tasks/" + id;
    }

    private URI http(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private URI socket(String id) {
        return URI.create("ws://127.0.0.1:" + port + route(id) + "/events/ws?preview=true");
    }

    private JsonNode schema(String field) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(field, Map.of("type", "string", "maxLength", 200)),
                        "required",
                        List.of(field),
                        "additionalProperties",
                        false));
    }

    private String client(String id, String capability) {
        access.save(
                new ApiAccess.Client(
                        id,
                        id,
                        "test",
                        true,
                        0,
                        Set.of(capability + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        8,
                        1000,
                        1000000,
                        120),
                "fixture");
        return access.issue(
                        id,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 600000),
                        "fixture")
                .apiKey();
    }

    private JsonNode request(
            HttpClient http, String method, String path, String key, Object body, int status)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(http(path))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-API-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        if (method.equals("POST")) builder.header("Idempotency-Key", UUID.randomUUID().toString());
        var result =
                http.send(
                        builder.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(
                                                        JSON.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(status, result.statusCode(), result.body());
        return JSON.readTree(result.body());
    }

    private Task create(HttpClient http, String key, String capability, String marker)
            throws Exception {
        var accepted =
                request(
                        http,
                        "POST",
                        "/api/v1/tasks",
                        key,
                        Map.of(
                                "capability_id",
                                capability,
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", marker)),
                        202);
        String id = accepted.path("id").asText(),
                run =
                        db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                id);
        var claimed = store.claim(run, "controlled-websocket-fixture", 120000);
        assertNotNull(claimed);
        return new Task(id, marker, claimed);
    }

    private Peer connect(HttpClient http, String key, String task, String cursor) throws Exception {
        var peer = new Peer();
        var builder =
                http.newWebSocketBuilder()
                        .header("X-API-Key", key)
                        .connectTimeout(Duration.ofSeconds(5));
        if (cursor != null) builder.header("Last-Event-ID", cursor);
        peer.socket = builder.buildAsync(socket(task), peer).get(10, TimeUnit.SECONDS);
        peer.first.get(10, TimeUnit.SECONDS);
        return peer;
    }

    private int reject(HttpClient http, String key, String task, String cursor) throws Exception {
        var builder =
                http.newWebSocketBuilder()
                        .header("X-API-Key", key)
                        .connectTimeout(Duration.ofSeconds(5));
        if (cursor != null) builder.header("Last-Event-ID", cursor);
        var failure =
                assertThrows(
                        ExecutionException.class,
                        () ->
                                builder.buildAsync(socket(task), new Peer())
                                        .get(10, TimeUnit.SECONDS));
        assertInstanceOf(WebSocketHandshakeException.class, failure.getCause());
        return ((WebSocketHandshakeException) failure.getCause()).getResponse().statusCode();
    }

    private void wave(ExecutorService writers, List<Task> tasks, String suffix) throws Exception {
        var barrier = new CyclicBarrier(tasks.size());
        var futures = new ArrayList<Future<?>>();
        for (var task : tasks)
            futures.add(
                    writers.submit(
                            () -> {
                                barrier.await(10, TimeUnit.SECONDS);
                                assertTrue(
                                        store.output(
                                                task.run(),
                                                ServerEvent.newBuilder()
                                                        .setType("text.delta")
                                                        .setText(task.marker() + suffix)
                                                        .build()));
                                return null;
                            }));
        for (var future : futures) future.get(15, TimeUnit.SECONDS);
    }

    @Test
    void simultaneousTaskSocketsKeepTheirJournalsWhenOneReconnectsAndAnotherIsCancelled()
            throws Exception {
        String app = "ws-isolation-" + UUID.randomUUID().toString().substring(0, 8),
                capability = app + "-shared";
        agents.create(
                new AgentConfiguration.Configuration(
                        capability,
                        0,
                        capability,
                        "Return one JSON answer.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "fixture");
        access.register(
                new ApiAccess.Capability(
                        capability, "1", capability, schema("text"), schema("answer"), 120),
                "fixture");
        String key = client(app, capability), foreign = client(app + "-foreign", capability);
        var peers = new ArrayList<Peer>();
        var tasks = new ArrayList<Task>();
        Peer resumed = null;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try (var writers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < TASKS; i++)
                tasks.add(
                        create(
                                http,
                                key,
                                capability,
                                "ONLY_TASK_" + i + "_" + UUID.randomUUID() + "_END"));
            assertEquals(
                    TASKS,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run r JOIN agent_api_task t ON"
                                + " t.run_id=r.run_id WHERE t.client_id=? AND r.status='RUNNING'",
                            Integer.class,
                            app));
            assertEquals(
                    TASKS, tasks.stream().map(task -> task.run().sessionId()).distinct().count());
            assertEquals(TASKS, tasks.stream().map(task -> task.run().id()).distinct().count());
            for (var task : tasks) peers.add(connect(http, key, task.id(), null));
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertEquals(TASKS, leases(app)));

            wave(writers, tasks, ":first");
            for (int i = 0; i < TASKS; i++) peers.get(i).preview(tasks.get(i).marker() + ":first");
            var disconnected = peers.getFirst();
            String cursor = disconnected.lastId();
            assertEquals(400, reject(http, key, tasks.getFirst().id(), tasks.get(1).id() + ":1"));
            assertEquals(404, reject(http, foreign, tasks.getFirst().id(), null));
            assertEquals(
                    TASKS,
                    leases(app),
                    "failed upgrades cannot consume or release another observer's lease");
            disconnected.disconnect();
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertEquals(TASKS - 1, leases(app)));
            assertEquals(
                    "RUNNING",
                    store.run(tasks.getFirst().run().id()).status(),
                    "closing a socket must not cancel its task");

            // All six write concurrently, including the task whose observer is offline.
            wave(writers, tasks, ":offline");
            for (int i = 1; i < TASKS; i++)
                peers.get(i).preview(tasks.get(i).marker() + ":offline");
            assertFalse(
                    disconnected.frames.stream()
                            .anyMatch(frame -> frame.toString().contains(":offline")));
            resumed = connect(http, key, tasks.getFirst().id(), cursor);
            resumed.preview(tasks.getFirst().marker() + ":offline");
            assertEquals(cursor, disconnected.lastId());
            assertTrue(
                    resumed.events().stream()
                            .allMatch(frame -> sequence(frame) > sequence(cursor)));

            var cancelled = tasks.getLast();
            request(http, "POST", route(cancelled.id()) + "/cancel", key, null, 200);
            peers.getLast().complete();
            assertEquals("CANCELLED", store.run(cancelled.run().id()).status());
            assertFalse(
                    store.output(
                            cancelled.run(),
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("FORBIDDEN_LATE_CALLBACK")
                                    .build()));
            for (int i = 0; i < TASKS - 1; i++)
                assertEquals("RUNNING", store.run(tasks.get(i).run().id()).status());
            var completed = new ArrayList<Future<?>>();
            for (int i = 0; i < TASKS - 1; i++) {
                var task = tasks.get(i);
                completed.add(
                        writers.submit(
                                () -> {
                                    store.complete(
                                            task.run(),
                                            "{\"answer\":\"" + task.marker() + ":complete\"}");
                                    return null;
                                }));
            }
            for (var future : completed) future.get(15, TimeUnit.SECONDS);
            resumed.complete();
            for (int i = 1; i < TASKS - 1; i++) peers.get(i).complete();

            for (int i = 0; i < TASKS; i++) {
                var task = tasks.get(i);
                var frames = new ArrayList<>(peers.get(i).frames);
                if (i == 0) frames.addAll(resumed.frames);
                assertJournal(task, frames, tasks);
                var state = request(http, "GET", route(task.id()), key, null, 200);
                assertEquals(
                        i == TASKS - 1 ? "CANCELLED" : "COMPLETED", state.path("status").asText());
                if (i < TASKS - 1)
                    assertEquals(
                            task.marker() + ":complete",
                            request(http, "GET", route(task.id()) + "/result", key, null, 200)
                                    .path("data")
                                    .path("answer")
                                    .asText());
            }
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertEquals(0, leases(app)));
            assertEquals(0, leases(app + "-foreign"));
        } finally {
            for (var peer : peers) peer.abort();
            if (resumed != null) resumed.abort();
            try {
                for (var task : tasks) store.cancelApiTask(task.run().sessionId(), task.run().id());
            } finally {
                http.close();
            }
        }
    }

    private int leases(String app) {
        return db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_stream_lease WHERE client_id=?",
                Integer.class,
                app);
    }

    private static long sequence(String id) {
        return Long.parseLong(id.substring(id.lastIndexOf(':') + 1));
    }

    private static long sequence(JsonNode frame) {
        return sequence(frame.path("id").asText());
    }

    private void assertJournal(Task task, List<JsonNode> frames, List<Task> tasks)
            throws Exception {
        var events = frames.stream().filter(frame -> frame.has("id")).toList();
        assertFalse(events.isEmpty());
        var persisted =
                db.queryForList(
                        "SELECT event_seq,event_type,data_json FROM agent_api_task_event WHERE"
                                + " task_id=? ORDER BY event_seq",
                        task.id());
        assertEquals(
                persisted.size(),
                events.size(),
                "disconnect/reconnect must preserve the exact task journal");
        long expected = 0;
        for (var frame : frames) {
            assertNotEquals("stream.error", frame.path("event").asText(), frame.toString());
            assertFalse(frame.toString().contains("FORBIDDEN_LATE_CALLBACK"));
            for (var other : tasks)
                if (other != task)
                    assertFalse(
                            frame.toString().contains(other.marker()),
                            "foreign task marker in " + task.id());
            if (!frame.has("id")) continue;
            assertEquals(task.id() + ":" + (++expected), frame.path("id").asText());
            assertEquals(task.id(), frame.path("data").path("task_id").asText());
            var row = persisted.get((int) expected - 1);
            assertEquals(row.get("event_type"), frame.path("event").asText());
            assertEquals(JSON.readTree((String) row.get("data_json")), frame.path("data"));
        }
        assertEquals(
                2,
                events.stream()
                        .filter(frame -> frame.path("event").asText().equals("task.preview"))
                        .count());
    }

    private static final class Peer implements WebSocket.Listener {
        volatile WebSocket socket;
        final List<JsonNode> frames = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> first = new CompletableFuture<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder message = new StringBuilder();

        @Override
        public void onOpen(WebSocket socket) {
            socket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            message.append(data);
            if (last)
                try {
                    frames.add(JSON.readTree(message.toString()));
                    message.setLength(0);
                    first.complete(null);
                } catch (Exception failure) {
                    closed.completeExceptionally(failure);
                    first.completeExceptionally(failure);
                }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closed.complete(status);
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable failure) {
            closed.completeExceptionally(failure);
            first.completeExceptionally(failure);
        }

        List<JsonNode> events() {
            return frames.stream().filter(frame -> frame.has("id")).toList();
        }

        String lastId() {
            return events().getLast().path("id").asText();
        }

        void preview(String text) {
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                            () ->
                                    assertTrue(
                                            frames.stream()
                                                    .anyMatch(
                                                            frame ->
                                                                    frame.path("event")
                                                                                    .asText()
                                                                                    .equals(
                                                                                            "task.preview")
                                                                            && frame.path("data")
                                                                                    .path("delta")
                                                                                    .asText()
                                                                                    .equals(text)),
                                            text));
        }

        void disconnect() throws Exception {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "reconnect fixture")
                    .get(5, TimeUnit.SECONDS);
            complete();
        }

        void complete() throws Exception {
            assertEquals(WebSocket.NORMAL_CLOSURE, closed.get(10, TimeUnit.SECONDS));
        }

        void abort() {
            if (socket != null && !socket.isOutputClosed()) socket.abort();
        }
    }
}
