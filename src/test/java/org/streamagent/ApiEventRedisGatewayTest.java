package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.access.ApiTaskEvents;
import org.streamagent.gateway.api.ApiEventStreams;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.infrastructure.output.RedisOutputCache;
import org.streamagent.proto.ServerEvent;

import java.net.ServerSocket;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Real Redis and SQL, with separate Worker and Gateway notification instances; no Runtime role. */
class ApiEventRedisGatewayTest {
    private static final class TestMeters extends SimpleMeterRegistry implements AutoCloseable {}

    private static final class TestDatabase extends DatabaseTasks implements AutoCloseable {}

    @TempDir Path directory;

    @Test
    void workerCommitWakesGatewayAndLostPubsubFallsBackToTheSameJournal() throws Exception {
        Process server = null;
        String supplied = System.getenv("REDIS_TEST_PORT");
        int port;
        if (supplied == null) {
            try (var socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            String binary =
                    Files.isExecutable(Path.of("/opt/homebrew/bin/redis-server"))
                            ? "/opt/homebrew/bin/redis-server"
                            : "redis-server";
            server =
                    new ProcessBuilder(
                                    binary,
                                    "--bind",
                                    "127.0.0.1",
                                    "--port",
                                    Integer.toString(port),
                                    "--save",
                                    "",
                                    "--appendonly",
                                    "no",
                                    "--dir",
                                    directory.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(directory.resolve("redis.log").toFile())
                            .start();
        } else port = Integer.parseInt(supplied);
        var connection = new LettuceConnectionFactory("127.0.0.1", port);
        connection.setTimeout(200);
        connection.afterPropertiesSet();
        connection.start();
        try {
            boolean ready = false;
            for (int i = 0; i < 30; i++)
                try (var redisConnection = connection.getConnection()) {
                    redisConnection.ping();
                    ready = true;
                    break;
                } catch (Exception failure) {
                    Thread.sleep(100);
                }
            assertTrue(ready, "Redis test server must be reachable");
            var redis = new StringRedisTemplate(connection);
            var cache =
                    new RedisOutputCache(
                            redis, true, "api-event-test-" + UUID.randomUUID(), 100, 3600);
            try (var meters = new TestMeters();
                    var worker =
                            new ApiEventNotifications(
                                    cache, redis, new DeploymentSettings("worker"), null);
                    var gateway =
                            new ApiEventNotifications(
                                    cache, redis, new DeploymentSettings("gateway"), meters);
                    var database = new TestDatabase();
                    var f = new ApiPlatformTest.Fixture("h2")) {
                worker.start();
                gateway.start();
                for (int i = 0; i < 100 && !gateway.redisSubscribed(); i++) Thread.sleep(20);
                assertTrue(gateway.redisSubscribed());
                assertFalse(
                        worker.redisSubscribed(),
                        "Worker publishes without starting a Gateway subscription");
                ReflectionTestUtils.setField(f.events, "notifications", worker);
                var gatewayEvents = spy(f.events);
                doReturn(gateway).when(gatewayEvents).notifications();
                var readLatch = new AtomicReference<>(new CountDownLatch(1));
                doAnswer(
                                call -> {
                                    var batch = (ApiTaskEvents.Batch) call.callRealMethod();
                                    readLatch.get().countDown();
                                    return batch;
                                })
                        .when(gatewayEvents)
                        .read(any(), anyLong());
                f.client("alpha");
                var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
                String task = (String) f.tasks.submit(caller, "redis-live", f.request()).get("id");
                String runId =
                        f.base.db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                task);
                var run = f.base.store.claim(runId, "worker", 60000);
                assertNotNull(run);
                var sub = gatewayEvents.open(caller, task, task + ":2", true);
                var streams =
                        new ApiEventStreams(
                                gatewayEvents,
                                database,
                                Duration.ofSeconds(10),
                                Duration.ofSeconds(2),
                                Duration.ofSeconds(30));
                var preview =
                        streams.stream(sub)
                                .filter(frame -> "task.preview".equals(frame.event()))
                                .next()
                                .toFuture();
                assertTrue(readLatch.get().await(2, TimeUnit.SECONDS));
                assertTrue(
                        f.base.store.output(
                                run,
                                ServerEvent.newBuilder()
                                        .setType("text.delta")
                                        .setText("redis-preview")
                                        .build()));
                var frame = preview.get(3, TimeUnit.SECONDS);
                assertEquals(task + ":3", frame.id());
                assertEquals("redis-preview", frame.data().get("delta"));
                assertTrue(
                        meters.get("agent.api.events.wakeup")
                                        .tags("source", "redis", "outcome", "received")
                                        .counter()
                                        .count()
                                > 0);
                for (int i = 0; i < 100 && gateway.subscribers() != 0; i++) Thread.sleep(10);
                assertEquals(0, gateway.subscribers());

                // Pub/Sub is advisory. Disconnect the Gateway listener while keeping SQL and Worker
                // alive.
                gateway.stop();
                assertFalse(gateway.redisSubscribed());
                readLatch.set(new CountDownLatch(1));
                var resumed = gatewayEvents.open(caller, task, task + ":3", true);
                var fallback =
                        new ApiEventStreams(
                                gatewayEvents,
                                database,
                                Duration.ofSeconds(10),
                                Duration.ofSeconds(2),
                                Duration.ofMillis(30));
                var next =
                        fallback.stream(resumed)
                                .filter(event -> "task.preview".equals(event.event()))
                                .next()
                                .toFuture();
                assertTrue(readLatch.get().await(2, TimeUnit.SECONDS));
                assertTrue(
                        f.base.store.output(
                                run,
                                ServerEvent.newBuilder()
                                        .setType("text.delta")
                                        .setText("fallback-preview")
                                        .build()));
                assertEquals(task + ":4", next.get(3, TimeUnit.SECONDS).id());
                assertTrue(
                        meters.get("agent.api.events.read")
                                        .tag("trigger", "fallback")
                                        .counter()
                                        .count()
                                > 0);
                assertEquals(
                        1,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
                verify(gatewayEvents, timeout(1000)).close(resumed);
            }
        } finally {
            connection.destroy();
            if (server != null && server.isAlive()) {
                server.destroyForcibly();
                server.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
