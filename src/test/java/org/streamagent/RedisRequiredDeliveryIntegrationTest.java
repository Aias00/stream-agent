package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.*;
import org.streamagent.infrastructure.output.RedisOutputNotifications;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:redis-required;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.models.mode=fake",
            "agent.redis.enabled=true",
            "agent.redis.required=true",
            "agent.redis.prefix=required-delivery-test",
            "agent.output.resilience.cache-failure-threshold=1"
        })
class RedisRequiredDeliveryIntegrationTest {
    static final Path DIRECTORY;
    static final int REDIS_PORT;
    static Process redis;

    static {
        try {
            DIRECTORY = Files.createTempDirectory("stream-agent-required-redis-");
            try (var socket = new ServerSocket(0)) {
                REDIS_PORT = socket.getLocalPort();
            }
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static void startRedis() throws Exception {
        redis =
                new ProcessBuilder(
                                System.getenv().getOrDefault("REDIS_TEST_BIN", "redis-server"),
                                "--bind",
                                "127.0.0.1",
                                "--port",
                                Integer.toString(REDIS_PORT),
                                "--save",
                                "",
                                "--appendonly",
                                "no",
                                "--dir",
                                DIRECTORY.toString())
                        .redirectErrorStream(true)
                        .redirectOutput(
                                ProcessBuilder.Redirect.appendTo(
                                        DIRECTORY.resolve("redis.log").toFile()))
                        .start();
    }

    static void stopRedis() throws Exception {
        if (redis != null && redis.isAlive()) {
            redis.destroy();
            if (!redis.waitFor(5, TimeUnit.SECONDS)) {
                redis.destroyForcibly();
                assertTrue(redis.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> REDIS_PORT);
    }

    @AfterAll
    static void cleanup() throws Exception {
        stopRedis();
    }

    @LocalServerPort int port;
    @Autowired RedisOutputNotifications delivery;
    @Autowired DurableStore store;

    void awaitDelivery(boolean expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (delivery.available() != expected && System.nanoTime() < deadline) Thread.sleep(25);
        assertEquals(expected, delivery.available());
    }

    @Test
    void outageStopsAdmissionAndClaimsThenRecoveryReplaysCommittedOutput() throws Exception {
        assertFalse(delivery.available(), "Redis deliberately starts after the application");
        startRedis();
        awaitDelivery(true);
        try (var peer = new WirePeer(port)) {
            peer.text("before Redis outage");
            peer.await("generation.completed");
            var credentials = peer.credentials;
            stopRedis();
            awaitDelivery(false);
            var http = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + port;
            assertEquals(
                    503,
                    http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(base + "/actuator/health/readiness"))
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode());
            assertEquals(
                    503,
                    http.send(
                                    HttpRequest.newBuilder(URI.create(base + "/api/sessions"))
                                            .header("Content-Type", "application/json")
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"client_stream_id\":\"unavailable\"}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode());
            peer.text("must not be accepted while delivery is down");
            peer.closed.get(5, TimeUnit.SECONDS);
            assertEquals(1, peer.snapshot().path("runs").size());
            // Directly seed a queued task to prove the Worker also pauses its own admission.
            var queued = store.create(UUID.randomUUID().toString());
            var binding =
                    store.attach(
                            queued.session_id(),
                            queued.resume_token(),
                            queued.client_stream_id(),
                            0);
            var accepted =
                    store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    1,
                                    "text.submit",
                                    "queued during outage",
                                    "",
                                    null));
            Thread.sleep(300);
            assertEquals("CREATED", store.run(accepted.runId()).status());
            startRedis();
            awaitDelivery(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!store.run(accepted.runId()).status().equals("COMPLETED")
                    && System.nanoTime() < deadline) Thread.sleep(25);
            assertEquals("COMPLETED", store.run(accepted.runId()).status());
            assertEquals(
                    200,
                    http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(base + "/actuator/health/readiness"))
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode());
            try (var resumed = new WirePeer(base, credentials, 0)) {
                assertTrue(
                        resumed.durable.stream()
                                .anyMatch(
                                        event ->
                                                event.path("type")
                                                        .asText()
                                                        .equals("generation.completed")));
                assertEquals(
                        resumed.durable.size(),
                        resumed.durable.stream()
                                .map(event -> event.path("server_seq").asLong())
                                .distinct()
                                .count());
                assertEquals(1, resumed.snapshot().path("runs").size());
            }
            store.detach(binding);
        }
    }
}
