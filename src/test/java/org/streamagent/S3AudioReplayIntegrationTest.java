package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.S3AudioStorage;
import org.streamagent.infrastructure.output.S3WireServer;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.TimeUnit;

class S3AudioReplayIntegrationTest {
    @Test
    @ResourceLock("java.lang.System.properties")
    void workerPersistsObjectsAndRuntimeReplaysWithoutAnySharedFilesystem() throws Exception {
        String access = System.getProperty("aws.accessKeyId"),
                secret = System.getProperty("aws.secretAccessKey");
        System.setProperty("aws.accessKeyId", "isolated-wire-test");
        System.setProperty("aws.secretAccessKey", "isolated-wire-test-secret");
        try (var server = new S3WireServer()) {
            var args =
                    new String[] {
                        "--server.port=0",
                        "--agent.grpc.port=0",
                        "--spring.datasource.url=jdbc:h2:mem:s3-"
                                + UUID.randomUUID()
                                + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "--agent.audio.storage.backend=s3",
                        "--agent.audio.storage.bucket=test-audio",
                        "--agent.audio.storage.endpoint=" + server.endpoint(),
                        "--agent.audio.storage.path-style=true",
                        "--agent.audio.storage.prefix=integration/audio/",
                        "--agent.redis.enabled=false",
                        "--agent.kafka.enabled=false",
                        "--agent.auth.enabled=false",
                        "--agent.login.enabled=false",
                        "--agent.admin.enabled=false",
                        "--management.tracing.enabled=false"
                    };
            try (var context =
                    new SpringApplicationBuilder(
                                    Application.class,
                                    OutputReplayIntegrationTest.FixtureModels.class)
                            .run(args)) {
                assertInstanceOf(S3AudioStorage.class, context.getBean(AudioStorage.class));
                int port = ((ReactiveWebServerApplicationContext) context).getWebServer().getPort();
                var store = context.getBean(DurableStore.class);
                var first = new WirePeer(port);
                first.text("object storage replay");
                String id = first.await("generation.started").path("run_id").asText();
                var credentials = first.credentials;
                first.close();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!store.run(id).status().equals("COMPLETED") && System.nanoTime() < end)
                    Thread.sleep(20);
                assertEquals("COMPLETED", store.run(id).status());
                assertEquals(1, server.objects.size());
                assertTrue(server.signed.get());
                assertTrue(server.conditional.get());
                var saved =
                        store.events(credentials.path("session_id").asText(), 0, 100).stream()
                                .filter(event -> event.getType().equals("audio.chunk"))
                                .toList();
                assertEquals(2, saved.size());
                assertTrue(
                        saved.stream()
                                .allMatch(
                                        event ->
                                                event.getAudio().isEmpty()
                                                        && event.getAudioLength() == 4800
                                                        && !event.getAudioRef().isEmpty()));
                try (var replay = new WirePeer("http://127.0.0.1:" + port, credentials, 0)) {
                    assertTrue(
                            replay.durable.stream()
                                    .anyMatch(
                                            event ->
                                                    event.path("type")
                                                            .asText()
                                                            .equals("generation.completed")));
                    assertEquals(2, replay.audio.size());
                    var bodies =
                            replay.audio.stream().map(Base64.getEncoder()::encodeToString).toList();
                    try (var again = new WirePeer("http://127.0.0.1:" + port, credentials, 0)) {
                        assertTrue(
                                again.durable.stream()
                                        .anyMatch(
                                                event ->
                                                        event.path("type")
                                                                .asText()
                                                                .equals("generation.completed")));
                        assertEquals(
                                bodies,
                                again.audio.stream()
                                        .map(Base64.getEncoder()::encodeToString)
                                        .toList());
                    }
                }
                // A forbidden PUT fails the next generation, without a durable dangling audio
                // reference.
                server.putStatus.set(403);
                try (var denied = new WirePeer(port)) {
                    denied.text("denied storage");
                    String failed = denied.await("generation.started").path("run_id").asText();
                    denied.await("generation.failed");
                    assertEquals("FAILED", store.run(failed).status());
                    assertTrue(
                            store
                                    .events(denied.credentials.path("session_id").asText(), 0, 100)
                                    .stream()
                                    .noneMatch(event -> event.getType().equals("audio.chunk")));
                }
            }
        } finally {
            restore("aws.accessKeyId", access);
            restore("aws.secretAccessKey", secret);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
