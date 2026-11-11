package org.streamagent.infrastructure.output;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.streamagent.proto.ServerEvent;

import software.amazon.awssdk.auth.credentials.*;

import java.time.Duration;
import java.util.concurrent.*;

class S3AudioStorageTest {
    static AudioStorageSettings settings(S3WireServer server, int concurrency) {
        return new AudioStorageSettings(
                "s3",
                "test-audio",
                "us-east-1",
                server.endpoint(),
                "deployment-a/audio/",
                true,
                concurrency,
                4800,
                1000,
                400,
                100);
    }

    static S3AudioStorage storage(AudioStorageSettings settings, SimpleMeterRegistry meters) {
        return new S3AudioStorage(
                settings,
                S3AudioStorage.build(
                        settings,
                        StaticCredentialsProvider.create(
                                AwsBasicCredentials.create(
                                        "isolated-test-key", "isolated-test-secret"))),
                meters);
    }

    static ServerEvent event(byte[] bytes) {
        return ServerEvent.newBuilder()
                .setType("audio.chunk")
                .setGenerationId("run-1")
                .setAudio(ByteString.copyFrom(bytes))
                .build();
    }

    @Test
    void independentNodesReuseImmutableObjectsAndVerifyActualBytes() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (AutoCloseable meterCloser = meters::close;
                var server = new S3WireServer();
                var worker = storage(settings(server, 2), meters);
                var runtime = storage(settings(server, 2), null)) {
            byte[] bytes = {0, 1, 2, -1, 42, 3};
            var original = event(bytes);
            var saved = worker.externalize(original);
            assertTrue(saved.getAudio().isEmpty());
            assertEquals(6, saved.getAudioLength());
            assertEquals(original.getGenerationId(), saved.getGenerationId());
            assertArrayEquals(bytes, runtime.hydrate(saved).getAudio().toByteArray());
            assertEquals(saved, runtime.externalize(original));
            assertEquals(1, server.objects.size());
            assertTrue(server.signed.get());
            assertTrue(server.conditional.get());
            assertTrue(server.checksum.get());
            assertTrue(
                    server.paths.stream()
                            .allMatch(
                                    path ->
                                            path.equals(
                                                    "/test-audio/deployment-a/audio/"
                                                            + saved.getAudioRef())));
            server.objects.replaceAll((key, value) -> new byte[] {9, 9, 9, 9, 9, 9});
            assertThrows(IllegalStateException.class, () -> runtime.hydrate(saved));
            assertThrows(IllegalStateException.class, () -> worker.externalize(original));
            assertEquals(
                    1,
                    meters.get("agent.audio.storage.requests")
                            .tag("operation", "put")
                            .tag("outcome", "success")
                            .counter()
                            .count());
            assertEquals(
                    1,
                    meters.get("agent.audio.storage.requests")
                            .tag("operation", "put")
                            .tag("outcome", "failure")
                            .counter()
                            .count());
        }
    }

    @Test
    void corruptMissingDeniedAndOversizedResponsesNeverBecomeAudio() throws Exception {
        try (var server = new S3WireServer();
                var audio = storage(settings(server, 2), null)) {
            var ref = audio.externalize(event(new byte[] {1, 2, 3, 4}));
            server.claimedLength = 100000000L;
            assertTimeoutPreemptively(
                    Duration.ofSeconds(3),
                    () -> assertThrows(IllegalStateException.class, () -> audio.hydrate(ref)));
            server.claimedLength = null;
            server.objects.replaceAll((key, value) -> new byte[] {1, 2});
            assertThrows(IllegalStateException.class, () -> audio.hydrate(ref));
            server.objects.clear();
            assertThrows(IllegalStateException.class, () -> audio.hydrate(ref));
            server.getStatus.set(403);
            var error = assertThrows(IllegalStateException.class, () -> audio.hydrate(ref));
            assertEquals("audio object storage unavailable", error.getMessage());
            assertNull(error.getCause());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 409, 500})
    void unsuccessfulWritesDoNotPublishReferences(int status) throws Exception {
        try (var server = new S3WireServer();
                var audio = storage(settings(server, 2), null)) {
            server.putStatus.set(status);
            assertThrows(
                    IllegalStateException.class, () -> audio.externalize(event(new byte[] {1, 2})));
            assertTrue(server.objects.isEmpty());
            assertEquals(0, server.gets.get());
        }
    }

    @Test
    void malformedReferencesAndByteBudgetsAreRejectedBeforeNetworkAccess() throws Exception {
        try (var server = new S3WireServer();
                var audio = storage(settings(server, 2), null)) {
            String hash = "a".repeat(64);
            var ref =
                    ServerEvent.newBuilder()
                            .setAudioSha256(hash)
                            .setAudioRef(hash + ".pcm")
                            .setAudioLength(2)
                            .build();
            for (var invalid :
                    new ServerEvent[] {
                        ref.toBuilder().setAudioRef("../" + hash + ".pcm").build(),
                        ref.toBuilder().setAudioSha256("A".repeat(64)).build(),
                        ref.toBuilder().setAudioLength(-1).build(),
                        ref.toBuilder().setAudioLength(0).build(),
                        ref.toBuilder().setAudioLength(4801).build()
                    }) assertThrows(IllegalStateException.class, () -> audio.hydrate(invalid));
            assertThrows(
                    IllegalStateException.class, () -> audio.externalize(event(new byte[4801])));
            assertEquals(0, server.paths.size());
            var text = ServerEvent.newBuilder().setText("hello").build();
            assertSame(text, audio.externalize(text));
            assertSame(text, audio.hydrate(text));
        }
    }

    @Test
    void admissionIsBoundedAndReleasedAfterCompletion() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (AutoCloseable meterCloser = meters::close;
                var server = new S3WireServer();
                var audio = storage(settings(server, 1), meters);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var ref = audio.externalize(event(new byte[] {1, 2}));
            server.entered = new CountDownLatch(1);
            server.release = new CountDownLatch(1);
            var inFlight = pool.submit(() -> audio.hydrate(ref));
            assertTrue(server.entered.await(2, TimeUnit.SECONDS));
            try {
                assertEquals(
                        "audio object storage busy",
                        assertThrows(IllegalStateException.class, () -> audio.hydrate(ref))
                                .getMessage());
                assertEquals(
                        1,
                        meters.get("agent.audio.storage.requests")
                                .tag("outcome", "rejected")
                                .counter()
                                .count());
            } finally {
                server.release.countDown();
            }
            assertEquals(2, inFlight.get(3, TimeUnit.SECONDS).getAudio().size());
            server.entered = null;
            assertEquals(2, audio.hydrate(ref).getAudio().size());
        }
    }

    @Test
    void aTricklingBodyHasATotalDeadlineAndDoesNotHoldAdmissionForever() throws Exception {
        try (var server = new S3WireServer();
                var audio = storage(settings(server, 1), null)) {
            var ref = audio.externalize(event(new byte[40]));
            server.drip = true;
            assertTimeoutPreemptively(
                    Duration.ofSeconds(3),
                    () -> assertThrows(IllegalStateException.class, () -> audio.hydrate(ref)));
            server.drip = false;
            assertEquals(40, audio.hydrate(ref).getAudio().size());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AudioStorageSettings.class)
    static class Settings {}

    final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withUserConfiguration(Settings.class, AudioStorageConfiguration.class)
                    .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void localRemainsTheDefaultAndS3IsAnExplicitExclusiveSelection() {
        runner.run(
                context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(AudioBlobs.class, context.getBean(AudioStorage.class));
                    assertEquals(1, context.getBeansOfType(AudioStorage.class).size());
                });
        runner.withPropertyValues(
                        "agent.audio.storage.backend=s3",
                        "agent.audio.storage.bucket=test-audio",
                        "agent.audio.storage.max-concurrent=3",
                        "agent.audio.storage.prefix=environment/audio/")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertInstanceOf(
                                    S3AudioStorage.class, context.getBean(AudioStorage.class));
                            assertEquals(
                                    3, context.getBean(AudioStorageSettings.class).maxConcurrent());
                            assertEquals(1, context.getBeansOfType(AudioStorage.class).size());
                        });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "backend=other",
                "backend=s3",
                "max-concurrent=0",
                "max-blob-bytes=2147483647",
                "prefix=../audio/",
                "prefix=audio//",
                "endpoint=http://storage.example",
                "endpoint=https://user:password@storage.example",
                "endpoint=https://storage.example/?secret=bad",
                "endpoint=https://storage.example/path",
                "attempt-timeout-ms=6000"
            })
    void invalidConfigurationFailsStartup(String invalid) {
        runner.withPropertyValues("agent.audio.storage." + invalid)
                .run(context -> assertNotNull(context.getStartupFailure()));
    }
}
