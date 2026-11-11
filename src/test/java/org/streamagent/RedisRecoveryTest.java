package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.streamagent.infrastructure.output.ActiveProjection;
import org.streamagent.infrastructure.output.ActiveProjectionSettings;
import org.streamagent.infrastructure.output.CacheAccess;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.output.OutputMaintenance;
import org.streamagent.infrastructure.output.OutputMaintenanceSettings;
import org.streamagent.infrastructure.output.OutputReadAdmission;
import org.streamagent.infrastructure.output.OutputResilienceSettings;
import org.streamagent.infrastructure.output.ProjectionRate;
import org.streamagent.infrastructure.output.ProjectionRateSettings;
import org.streamagent.infrastructure.output.RedisOutputCache;
import org.streamagent.infrastructure.output.RedisRecoveryConfiguration;
import org.streamagent.infrastructure.output.RedisRecoverySettings;

import java.net.ServerSocket;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

class RedisRecoveryTest {
    @TempDir Path directory;

    Process start(int port) throws Exception {
        return new ProcessBuilder(
                        System.getenv().getOrDefault("REDIS_TEST_BIN", "redis-server"),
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
                .redirectOutput(
                        ProcessBuilder.Redirect.appendTo(directory.resolve("redis.log").toFile()))
                .start();
    }

    static void stop(Process process) throws Exception {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    static void project(OutputLog log, RedisOutputCache cache, String session, long high)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cache.last(session) < high && System.nanoTime() < deadline) {
            log.project();
            Thread.sleep(25);
        }
        assertEquals(high, cache.last(session));
    }

    @Test
    void realRedisOutageBypassesNetworkAndRecoversWithoutSkippingDatabaseEvents() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Process server = start(port);
        var resourcesBuilder =
                io.lettuce.core.resource.ClientResources.builder()
                        .ioThreadPoolSize(2)
                        .computationThreadPoolSize(2);
        var configuration = new RedisRecoveryConfiguration();
        configuration
                .outputReconnectBounds(new RedisRecoverySettings(50, 200))
                .customize(resourcesBuilder);
        var resources = resourcesBuilder.build();
        var client =
                org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
                        .builder()
                        .clientResources(resources)
                        .commandTimeout(java.time.Duration.ofMillis(100))
                        .build();
        var connection =
                new LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                "127.0.0.1", port),
                        client);
        connection.afterPropertiesSet();
        connection.start();
        RedisRecoveryConfiguration.RecoveryListener recovery = null;
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var redis = new StringRedisTemplate(connection);
            boolean ready = false;
            for (int i = 0; i < 50; i++)
                try {
                    connection.getConnection().ping();
                    ready = true;
                    break;
                } catch (RuntimeException ex) {
                    Thread.sleep(50);
                }
            assertTrue(ready);
            var settings = new OutputResilienceSettings(1, 4, 10000, 10000, 4, 500, 64, 25);
            var meters = new SimpleMeterRegistry();
            var access = new CacheAccess(settings, meters);
            recovery = configuration.outputTransportRecovery(resources, access, true);
            var p = new RedisProperties();
            p.setPort(port);
            var cache =
                    new RedisOutputCache(
                            redis, true, "recovery", 100, 60, f.db.getDataSource(), p, access);
            var store = spy(f.store);
            var log =
                    new OutputLog(
                            store,
                            cache,
                            0,
                            64,
                            128,
                            new OutputMaintenance(f.db, f.store, new OutputMaintenanceSettings()),
                            new OutputReadAdmission(settings, meters),
                            new ProjectionRate(new ProjectionRateSettings(10, 1), meters),
                            new ActiveProjection(
                                    f.db,
                                    f.store,
                                    new OutputMaintenanceSettings(),
                                    new ActiveProjectionSettings(1)));
            var binding = DurableStoreTest.bind(f.store);
            f.store.accept(binding, DurableStoreTest.command(1, "continuous"));
            var expected = f.store.events(binding.sessionId(), 0, 100);
            assertFalse(expected.isEmpty());
            project(log, cache, binding.sessionId(), expected.size());
            clearInvocations(store);
            assertEquals(expected, log.read(binding.sessionId(), 0, expected.size()));
            verifyNoInteractions(store);
            stop(server);
            assertEquals(expected, log.read(binding.sessionId(), 0, expected.size()));
            assertTrue(access.open());
            for (int i = 0; i < 10; i++)
                assertEquals(
                        expected,
                        log.read(binding.sessionId(), 0, expected.size(), expected.size()));
            assertTrue(
                    meters.counter("agent.output.cache.requests", "outcome", "bypassed").count()
                            > 0);
            server = start(port);
            long restartedAt = System.nanoTime();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean recovered = false;
            while (System.nanoTime() < deadline)
                try {
                    cache.read(binding.sessionId(), 0, 100);
                    recovered = true;
                    break;
                } catch (RuntimeException ex) {
                    Thread.sleep(50);
                }
            assertTrue(recovered);
            assertTrue(
                    System.nanoTime() - restartedAt < TimeUnit.SECONDS.toNanos(4),
                    "transport activation must bypass the ten-second circuit cooldown");
            assertFalse(access.open());
            project(log, cache, binding.sessionId(), expected.size());
            assertEquals(
                    2 * expected.size(),
                    meters.counter("agent.output.projection.budget", "outcome", "attempted")
                            .count());
            clearInvocations(store);
            assertEquals(expected, log.read(binding.sessionId(), 0, expected.size()));
            verifyNoInteractions(store);
            assertEquals(0, access.inFlight());
        } finally {
            if (recovery != null) recovery.close();
            connection.destroy();
            resources.shutdown().get(5, TimeUnit.SECONDS);
            stop(server);
        }
    }
}
