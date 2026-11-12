package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Real child JVM + SIGKILL + file database, rather than simulated in-memory recovery. */
class RestartRecoveryTest {
    @TempDir Path directory;
    Process process;
    boolean contextReads;
    String base;

    // File database fsync and child JVM scheduling can pause for seconds on shared CI hosts.
    void start() throws Exception {
        start(100);
    }

    void start(long pollMs, String... extra) throws Exception {
        start(pollMs, false, extra);
    }

    void start(long pollMs, boolean pauseWorker, String... extra) throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        base = "http://127.0.0.1:" + port;
        String javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp =
                System.getProperty(
                        "surefire.test.class.path", System.getProperty("java.class.path"));
        var arguments =
                new ArrayList<>(
                        List.of(
                                javaBinary,
                                "-cp",
                                cp,
                                pauseWorker
                                        ? QueuedApplication.class.getName()
                                        : contextReads
                                                ? ContextApplication.class.getName()
                                                : "org.streamagent.Application",
                                "--server.port=" + port,
                                "--agent.grpc.port=0",
                                "--agent.models.mode=fake",
                                "--spring.datasource.url=jdbc:h2:file:"
                                        + directory.resolve("state")
                                        + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0;MAX_COMPACT_TIME=60000",
                                "--agent.worker.poll-ms=" + pollMs,
                                "--agent.worker.lease-ms=5000",
                                "--agent.worker.renew-ms=300",
                                "--agent.kafka.enabled=false"));
        // Replace defaults rather than supplying duplicate Spring command-line properties.
        for (String argument : extra) {
            String key = argument.substring(0, argument.indexOf('=') + 1);
            arguments.removeIf(value -> value.startsWith(key));
            arguments.add(argument);
        }
        process =
                new ProcessBuilder(arguments)
                        .redirectErrorStream(true)
                        .redirectOutput(processLog(port).toFile())
                        .start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (System.nanoTime() < end) {
            if (!process.isAlive())
                throw new AssertionError("child failed: " + Files.readString(processLog(port)));
            if (contextReads
                    && !Files.readString(processLog(port))
                            .contains("RESTART_FIXTURE_CONTEXT_ALLOWED")) {
                Thread.sleep(50);
                continue;
            }
            if (pauseWorker
                    && !Files.readString(processLog(port))
                            .contains("RESTART_FIXTURE_WORKER_STOPPED")) {
                Thread.sleep(50);
                continue;
            }
            try {
                if (HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(URI.create(base + "/api/config"))
                                                .timeout(java.time.Duration.ofSeconds(1))
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode()
                        == 200) return;
            } catch (Exception ignored) {
            }
            Thread.sleep(50);
        }
        throw new AssertionError("child startup timeout");
    }

    /** This context fixture explicitly grants the resources its completed run must retrieve. */
    public static final class ContextApplication {
        public static void main(String[] arguments) {
            var app =
                    org.springframework.boot.SpringApplication.run(
                            org.streamagent.Application.class, arguments);
            var acl = app.getBean(org.streamagent.domain.security.AgentAcl.class);
            if (acl.get("default", "", "").revision() == 0)
                acl.save(
                        "default",
                        new org.streamagent.domain.security.AgentAcl.Policy(
                                "default",
                                "",
                                "",
                                0,
                                List.of(
                                        new org.streamagent.domain.security.AgentAcl.Permission(
                                                "knowledge:session:self", Set.of("read")),
                                        new org.streamagent.domain.security.AgentAcl.Permission(
                                                "memory:session:self", Set.of("read")))),
                        "restart-fixture");
            System.out.println("RESTART_FIXTURE_CONTEXT_ALLOWED");
        }
    }

    /** Test-only launcher: keep Gateway/Runtime alive while no Worker can claim the queue. */
    public static final class QueuedApplication {
        public static void main(String[] arguments) {
            var application =
                    org.springframework.boot.SpringApplication.run(
                            org.streamagent.Application.class, arguments);
            application.getBean(org.streamagent.worker.execution.RunWorker.class).stop();
            System.out.println("RESTART_FIXTURE_WORKER_STOPPED");
        }
    }

    Path processLog(int port) throws Exception {
        Path logs = Path.of("target", "restart-process-logs");
        Files.createDirectories(logs);
        return logs.resolve("process-" + port + ".log");
    }

    void kill() throws Exception {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void admittedModelWithoutOutputRequiresExplicitRetryAfterHardCrash() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var provider =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext(
                "/v1/chat/completions",
                exchange -> {
                    requests.incrementAndGet();
                    entered.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        provider.start();
        String[] modelArguments = {
            "--agent.models.mode=compatible",
            "--agent.models.chat-model=fixture",
            "--agent.models.base-url=http://127.0.0.1:" + provider.getAddress().getPort() + "/v1"
        };
        try {
            start(100, modelArguments);
            JsonNode credentials;
            String id;
            try (var first = new WirePeer(base, null, 0)) {
                credentials = first.credentials;
                first.text("inspect admitted request after restart");
                id = first.await("generation.started").path("run_id").asText();
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                kill();
                release.countDown();
            }
            // Keep the same provider on restart: a second request must not be hidden
            // by switching to the fake adapter after the crash.
            start(100, modelArguments);
            try (var resumed = new WirePeer(base, credentials, 0)) {
                if (resumed.durable.stream()
                        .noneMatch(e -> e.path("type").asText().equals("run.recovery_required")))
                    resumed.await("run.recovery_required", 30);
                assertFalse(
                        resumed.durable.stream()
                                .anyMatch(
                                        e ->
                                                Set.of(
                                                                "run.requeued",
                                                                "generation.completed",
                                                                "text.delta")
                                                        .contains(e.path("type").asText())));
                var runs = resumed.snapshot().path("runs");
                assertEquals(1, runs.size());
                assertEquals(id, runs.get(0).path("run_id").asText());
                assertEquals("RECOVERY_REQUIRED", runs.get(0).path("status").asText());
                assertEquals("", runs.get(0).path("output_text").asText());
                assertEquals(0, runs.get(0).path("output_seq").asLong());
                assertEquals(
                        1,
                        requests.get(),
                        "crash recovery must not repeat an admitted model request");
            }
        } finally {
            release.countDown();
            provider.stop(0);
            kill();
        }
    }

    @Test
    void acceptedQueuedAudioSurvivesRestartAndExecutesAutomatically() throws Exception {
        try {
            // Poll delays no longer suspend execution: commit notifications wake the
            // Worker immediately. Explicitly stop only the first process's Worker.
            start(100, true);
            JsonNode credentials;
            long cursor;
            try (var first = new WirePeer(base, null, 0)) {
                credentials = first.credentials;
                first.audio(new byte[640]);
                assertNotNull(first.acks.poll(3, TimeUnit.SECONDS));
                assertEquals(
                        "CREATED", first.snapshot().path("runs").get(0).path("status").asText());
                cursor = first.cursor;
                kill();
            }
            start();
            try (var resumed = new WirePeer(base, credentials, cursor)) {
                if (resumed.durable.stream()
                        .noneMatch(e -> e.path("type").asText().equals("generation.completed")))
                    resumed.await("generation.completed");
                assertTrue(
                        resumed.durable.stream()
                                .anyMatch(
                                        e ->
                                                e.path("type").asText().equals("transcript.final")
                                                        && e.path("text")
                                                                .asText()
                                                                .contains("640")));
                assertEquals(1, resumed.snapshot().path("runs").size());
                assertEquals(
                        "COMPLETED",
                        resumed.snapshot().path("runs").get(0).path("status").asText());
            }
        } finally {
            kill();
        }
    }

    void awaitRun(WirePeer peer, String type, String id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < end) {
            var event = peer.events.poll(100, TimeUnit.MILLISECONDS);
            if (event != null
                    && event.path("type").asText().equals(type)
                    && event.path("run_id").asText().equals(id)) return;
        }
        fail("Missing " + type + " for run " + id + "; snapshot=" + peer.snapshot());
    }

    JsonNode contextRequest(JsonNode credentials, String method, String path, String body)
            throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create(
                                        base
                                                + "/api/sessions/"
                                                + credentials.path("session_id").asText()
                                                + path))
                        .header(
                                "Authorization",
                                "Bearer " + credentials.path("resume_token").asText())
                        .header("X-Client-Stream", credentials.path("client_stream_id").asText())
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        var response =
                HttpClient.newHttpClient()
                        .send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return WirePeer.JSON.readTree(response.body());
    }

    @Test
    void knowledgeAndMemorySurviveHardRestartAndAreUsedByTheWorker() throws Exception {
        contextReads = true;
        try {
            start();
            JsonNode credentials;
            String document;
            try (var peer = new WirePeer(base, null, 0)) {
                credentials = peer.credentials;
                document =
                        contextRequest(
                                        credentials,
                                        "POST",
                                        "/knowledge",
                                        "{\"title\":\"Redis"
                                            + " recovery\",\"source\":\"manual://redis\",\"content\":\"Redis"
                                            + " 断线重连通过持久游标重放消息。\"}")
                                .path("document_id")
                                .asText();
                contextRequest(
                        credentials,
                        "PUT",
                        "/memory/language",
                        "{\"text\":\"简体中文\",\"ttl_seconds\":3600}");
                kill();
            }
            start();
            assertEquals(
                    document,
                    contextRequest(credentials, "GET", "/knowledge", null)
                            .get(0)
                            .path("document_id")
                            .asText());
            assertEquals(
                    "简体中文",
                    contextRequest(credentials, "GET", "/memory", null)
                            .get(0)
                            .path("text")
                            .asText());
            try (var peer = new WirePeer(base, credentials, 0)) {
                peer.text("Redis 断线重连");
                var ack = peer.acks.poll(5, TimeUnit.SECONDS);
                assertNotNull(ack);
                String run = ack.path("run_id").asText();
                awaitRun(peer, "generation.completed", run);
                var audit = contextRequest(credentials, "GET", "/runs/" + run + "/context", null);
                assertEquals(
                        document,
                        audit.path("provenance")
                                .path("knowledge")
                                .get(0)
                                .path("document_id")
                                .asText());
                assertEquals(1, audit.path("provenance").path("memory").size());
            }
        } finally {
            kill();
        }
    }

    @Test
    void repeatedDisconnectAndCancellationKeepFileDatabaseUsable() throws Exception {
        try {
            start();
            JsonNode credentials = null;
            for (int i = 0; i < 6; i++) {
                try (var peer = new WirePeer(base, credentials, 0)) {
                    credentials = peer.credentials;
                    peer.text("切换连接与取消 " + i);
                    var ack = peer.acks.poll(5, TimeUnit.SECONDS);
                    assertNotNull(ack);
                    awaitRun(peer, "text.delta", ack.path("run_id").asText());
                    assertFalse(peer.snapshot().has("error"));
                }
            }
            try (var peer = new WirePeer(base, credentials, 0)) {
                peer.text("最终完成");
                var ack = peer.acks.poll(5, TimeUnit.SECONDS);
                assertNotNull(ack);
                awaitRun(peer, "generation.completed", ack.path("run_id").asText());
                assertEquals(7, peer.snapshot().path("runs").size());
                assertEquals(
                        "COMPLETED", peer.snapshot().path("runs").get(0).path("status").asText());
            }
        } finally {
            kill();
        }
    }

    @Test
    void survivesLostAckHardCrashReplayAndExplicitRetry() throws Exception {
        try {
            start();
            JsonNode credentials;
            Map<String, Object> command;
            String id;
            long cursor;
            try (var first = new WirePeer(base, null, 0)) {
                credentials = first.credentials;
                command = first.text("进程强杀恢复测试");
                id = first.await("generation.started").path("generation_id").asText();
                cursor = first.cursor;
                first.await("text.delta"); // Committed partial output deliberately blocks automatic
                // restart.
                kill(); // Do not rely on a clean shutdown hook or on a command ACK.
            }
            start();
            try (var resumed = new WirePeer(base, credentials, 0)) {
                assertTrue(
                        resumed.durable.stream()
                                .anyMatch(e -> e.path("type").asText().equals("run.created")));
                boolean recovered =
                        resumed.durable.stream()
                                .anyMatch(
                                        e ->
                                                e.path("type")
                                                        .asText()
                                                        .equals("run.recovery_required"));
                if (!recovered) resumed.await("run.recovery_required");
                resumed.raw(command);
                var ack = resumed.acks.poll(3, TimeUnit.SECONDS);
                assertNotNull(ack);
                assertEquals("duplicate", ack.path("text").asText());
                assertEquals(id, ack.path("run_id").asText());
                assertEquals(1, resumed.snapshot().path("runs").size());
                resumed.command("run.retry", Map.of("run_id", id));
                String next = resumed.await("generation.started").path("run_id").asText();
                assertNotEquals(id, next);
                resumed.await("generation.completed", 30);
                assertEquals(2, resumed.snapshot().path("runs").size());
                long expected = 1;
                for (var event : resumed.durable)
                    assertEquals(expected++, event.path("server_seq").asLong());
                assertTrue(resumed.cursor > cursor);
            }
            // A later restart replays only events beyond the client's committed cursor.
            kill();
            start();
            try (var replay = new WirePeer(base, credentials, cursor)) {
                assertFalse(replay.durable.isEmpty());
                assertEquals(cursor + 1, replay.durable.getFirst().path("server_seq").asLong());
                assertTrue(
                        replay.durable.stream()
                                .anyMatch(e -> e.path("type").asText().equals("text.final")));
            }
        } finally {
            kill();
        }
    }
}
