package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.*;

import org.flywaydb.core.Flyway;
import org.h2.tools.Server;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.*;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

/** Five separate JVMs, a network database, real gRPC mTLS, and process crashes. */
class DistributedDeploymentTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static int port() throws Exception {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    static final class Cluster implements AutoCloseable {
        final Map<String, Process> nodes = new ConcurrentHashMap<>();
        final Path directory;
        final DurableStoreTest.Fixture mysql;
        final Server h2;
        final String url, user, password;
        final JdbcTemplate db;
        final DurableStore store;
        final boolean authenticated;

        Cluster(String backend) throws Exception {
            this(backend, false);
        }

        Cluster(String backend, boolean authenticated) throws Exception {
            this.authenticated = authenticated;
            directory = Files.createTempDirectory("stream-agent-distributed-");
            if (backend.equals("h2")) {
                mysql = null;
                h2 =
                        Server.createTcpServer(
                                        "-tcpPort",
                                        String.valueOf(port()),
                                        "-tcpDaemon",
                                        "-ifNotExists")
                                .start();
                url =
                        "jdbc:h2:tcp://127.0.0.1:"
                                + h2.getPort()
                                + "/mem:cluster-"
                                + UUID.randomUUID()
                                + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
                user = "sa";
                password = "";
                var source = new DriverManagerDataSource(url, user, password);
                Flyway.configure().dataSource(source).load().migrate();
                db = new JdbcTemplate(source);
                store =
                        new DurableStore(
                                db,
                                new TransactionTemplate(new DataSourceTransactionManager(source)),
                                new com.fasterxml.jackson.databind.ObjectMapper());
            } else {
                h2 = null;
                mysql = new DurableStoreTest.Fixture(backend);
                db = mysql.db;
                store = mysql.store;
                url = backend.substring(0, backend.lastIndexOf('/') + 1) + mysql.mysqlName;
                user = "root";
                password = "test-password";
            }
            var cert =
                    new ProcessBuilder(
                                    "openssl",
                                    "req",
                                    "-x509",
                                    "-newkey",
                                    "rsa:2048",
                                    "-nodes",
                                    "-keyout",
                                    directory.resolve("key.pem").toString(),
                                    "-out",
                                    directory.resolve("cert.pem").toString(),
                                    "-days",
                                    "1",
                                    "-subj",
                                    "/CN=localhost",
                                    "-addext",
                                    "subjectAltName=DNS:localhost,IP:127.0.0.1")
                            .redirectErrorStream(true)
                            .redirectOutput(directory.resolve("certificate.log").toFile())
                            .start();
            assertTrue(cert.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, cert.exitValue());
        }

        int start(
                String name,
                String role,
                int http,
                int grpc,
                String target,
                String... modelOverrides)
                throws Exception {
            var args =
                    new ArrayList<>(
                            List.of(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-Xmx192m",
                                    "-cp",
                                    System.getProperty(
                                            "surefire.test.class.path",
                                            System.getProperty("java.class.path")),
                                    "org.streamagent.Application",
                                    "--agent.deployment.role=" + role,
                                    "--server.port=" + http,
                                    "--agent.grpc.port=" + grpc,
                                    "--agent.grpc.target=" + target,
                                    "--agent.grpc.service-key=cluster-fixture-key",
                                    "--agent.grpc.tls-enabled=true",
                                    "--agent.grpc.certificate=" + directory.resolve("cert.pem"),
                                    "--agent.grpc.private-key=" + directory.resolve("key.pem"),
                                    "--agent.grpc.trust-certificate="
                                            + directory.resolve("cert.pem"),
                                    "--spring.datasource.url=" + url,
                                    "--spring.datasource.username=" + user,
                                    "--spring.datasource.password=" + password,
                                    "--agent.models.mode=fake",
                                    "--agent.kafka.enabled=false",
                                    "--agent.worker.id=" + name,
                                    "--agent.worker.lease-ms=4000",
                                    "--agent.worker.renew-ms=500",
                                    "--agent.output.blob-dir=" + directory.resolve("audio")));
            if (authenticated)
                args.addAll(
                        List.of(
                                "--agent.auth.enabled=true",
                                "--agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
                                "--agent.auth.issuer=test-issuer",
                                "--agent.auth.audience=test-app"));
            if (modelOverrides.length > 0) {
                args.remove("--agent.models.mode=fake");
                args.addAll(List.of(modelOverrides));
            }
            String redis = System.getenv("REDIS_TEST_PORT");
            if (redis != null)
                args.addAll(
                        List.of(
                                "--agent.redis.enabled=true",
                                "--spring.data.redis.port=" + redis,
                                "--agent.redis.prefix=cluster-" + directory.getFileName()));
            Path logs = Path.of("target", "distributed-process-logs");
            Files.createDirectories(logs);
            Path log = logs.resolve(directory.getFileName() + "-" + name + ".log");
            var process =
                    new ProcessBuilder(args)
                            .redirectErrorStream(true)
                            .redirectOutput(log.toFile())
                            .start();
            nodes.put(name, process);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < end) {
                if (!process.isAlive())
                    throw new AssertionError("node failed: " + Files.readString(log));
                if (http == 0) {
                    var assigned =
                            java.util.regex.Pattern.compile("Netty started on port ([0-9]+)")
                                    .matcher(Files.readString(log));
                    if (assigned.find()) http = Integer.parseInt(assigned.group(1));
                    else {
                        Thread.sleep(100);
                        continue;
                    }
                }
                try {
                    var response =
                            HttpClient.newHttpClient()
                                    .send(
                                            HttpRequest.newBuilder(
                                                            URI.create(
                                                                    "http://127.0.0.1:"
                                                                            + http
                                                                            + "/actuator/health/readiness"))
                                                    .timeout(Duration.ofSeconds(2))
                                                    .build(),
                                            HttpResponse.BodyHandlers.discarding());
                    if (response.statusCode() == 200) return http;
                } catch (Exception ignored) {
                }
                Thread.sleep(100);
            }
            throw new AssertionError("node readiness timeout: " + Files.readString(log));
        }

        void kill(String name) throws Exception {
            var process = nodes.remove(name);
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }

        void stopGracefully(String name) throws Exception {
            var process = nodes.remove(name);
            assertNotNull(process);
            process.destroy();
            if (!process.waitFor(25, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("Worker did not drain before shutdown");
            }
        }

        public void close() throws Exception {
            for (String name : new ArrayList<>(nodes.keySet())) kill(name);
            if (mysql != null) mysql.close();
            if (h2 != null) h2.stop();
        }
    }

    static void awaitReady(int http) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (System.nanoTime() < end) {
            try {
                if (HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(
                                                        URI.create(
                                                                "http://127.0.0.1:"
                                                                        + http
                                                                        + "/actuator/health/readiness"))
                                                .timeout(Duration.ofSeconds(2))
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode()
                        == 200) return;
            } catch (Exception ignored) {
            }
            Thread.sleep(100);
        }
        fail("Gateway did not reconnect its gRPC channel");
    }

    static void awaitRun(WirePeer peer, String type, String id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < end) {
            var event = peer.events.poll(100, TimeUnit.MILLISECONDS);
            if (event != null
                    && event.path("type").asText().equals(type)
                    && event.path("run_id").asText().equals(id)) return;
        }
        fail("Missing " + type + " for " + id + "; snapshot=" + peer.snapshot());
    }

    static String send(WirePeer peer, String text) throws Exception {
        peer.acks.clear();
        var command = peer.text(text);
        var ack = peer.acks.poll(5, TimeUnit.SECONDS);
        assertNotNull(ack);
        assertEquals(command.get("command_id"), ack.path("command_id").asText());
        return ack.path("run_id").asText();
    }

    @ParameterizedTest
    @MethodSource("databases")
    @Timeout(240)
    void recoversAcrossGatewaysWorkersAndRuntimeUsingSharedState(String backend) throws Exception {
        try (var cluster = new Cluster(backend, true)) {
            int grpc = port();
            String target = "dns:///localhost:" + grpc;
            cluster.start("runtime", "runtime", 0, grpc, "");
            var channel =
                    NettyChannelBuilder.forAddress("localhost", grpc)
                            .sslContext(
                                    GrpcSslContexts.forClient()
                                            .trustManager(
                                                    cluster.directory.resolve("cert.pem").toFile())
                                            .keyManager(
                                                    cluster.directory.resolve("cert.pem").toFile(),
                                                    cluster.directory.resolve("key.pem").toFile())
                                            .build())
                            .build();
            try {
                var denied = new CompletableFuture<Status>();
                SessionServiceGrpc.newStub(channel)
                        .connect(
                                new io.grpc.stub.StreamObserver<ServerEvent>() {
                                    public void onNext(ServerEvent e) {}

                                    public void onError(Throwable e) {
                                        denied.complete(Status.fromThrowable(e));
                                    }

                                    public void onCompleted() {
                                        denied.complete(Status.OK);
                                    }
                                });
                assertEquals(
                        Status.Code.UNAUTHENTICATED, denied.get(10, TimeUnit.SECONDS).getCode());
            } finally {
                channel.shutdownNow();
                channel.awaitTermination(3, TimeUnit.SECONDS);
            }
            int gateway1 = cluster.start("gateway1", "gateway", 0, 0, target),
                    gateway2 = cluster.start("gateway2", "gateway", 0, 0, target);
            JsonNode credentials;
            String first;
            long cursor;
            var http = HttpClient.newHttpClient();
            String jwt =
                    SessionSecurityTest.token(
                            "cluster-tenant",
                            "cluster-user",
                            "runs:read runs:execute runs:cancel",
                            "test-issuer",
                            "test-app",
                            System.currentTimeMillis() + 600000);
            var created =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + gateway1
                                                            + "/api/sessions"))
                                    .header("Authorization", jwt)
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "{\"client_stream_id\":\"authenticated_cluster\"}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, created.statusCode(), created.body());
            var authenticated =
                    ((com.fasterxml.jackson.databind.node.ObjectNode)
                                    WirePeer.JSON.readTree(created.body()))
                            .put("identity_token", jwt);
            assertEquals(
                    "cluster-tenant",
                    cluster.db.queryForObject(
                            "SELECT tenant_id FROM agent_session WHERE session_id=?",
                            String.class,
                            authenticated.path("session_id").asText()));
            var deniedCreate =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + gateway2
                                                            + "/api/sessions"))
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "{\"client_stream_id\":\"anonymous\"}"))
                                    .build(),
                            HttpResponse.BodyHandlers.discarding());
            assertEquals(401, deniedCreate.statusCode());
            try (var peer = new WirePeer("http://127.0.0.1:" + gateway1, authenticated, 0)) {
                credentials = peer.credentials;
                first = send(peer, "queued before workers");
                assertEquals("CREATED", cluster.store.run(first).status());
                cursor = peer.cursor;
                cluster.kill("gateway1");
            }
            try (var peer = new WirePeer("http://127.0.0.1:" + gateway2, credentials, cursor)) {
                cluster.start("worker1", "worker", 0, 0, "");
                cluster.start("worker2", "worker", 0, 0, "");
                awaitRun(peer, "generation.completed", first);
                assertEquals(1, cluster.store.run(first).epoch());
                String crashed = send(peer, "worker crash " + "任务".repeat(100));
                awaitRun(peer, "text.delta", crashed);
                String owner = cluster.store.run(crashed).owner();
                assertTrue(Set.of("worker1", "worker2").contains(owner));
                cluster.kill(owner);
                awaitRun(peer, "run.recovery_required", crashed);
                assertEquals("RECOVERY_REQUIRED", cluster.store.run(crashed).status());
                peer.acks.clear();
                peer.command("run.retry", Map.of("run_id", crashed));
                var retryAck = peer.acks.poll(5, TimeUnit.SECONDS);
                assertNotNull(retryAck);
                String retry = retryAck.path("run_id").asText();
                assertNotEquals(crashed, retry);
                awaitRun(peer, "generation.completed", retry);
                String detached = send(peer, "runtime crash " + "恢复".repeat(30));
                awaitRun(peer, "text.delta", detached);
                long received = peer.cursor;
                cluster.kill("runtime");
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!cluster.store.run(detached).status().equals("COMPLETED")
                        && System.nanoTime() < end) Thread.sleep(100);
                assertEquals("COMPLETED", cluster.store.run(detached).status());
                cluster.start("runtime-restarted", "runtime", 0, grpc, "");
                awaitReady(gateway2);
                try (var resumed =
                        new WirePeer("http://127.0.0.1:" + gateway2, credentials, received)) {
                    assertTrue(
                            resumed.durable.stream()
                                    .anyMatch(
                                            e ->
                                                    e.path("type")
                                                                    .asText()
                                                                    .equals("generation.completed")
                                                            && e.path("run_id")
                                                                    .asText()
                                                                    .equals(detached)));
                    long expected = received + 1;
                    for (var event : resumed.durable)
                        assertEquals(expected++, event.path("server_seq").asLong());
                    assertEquals(4, resumed.snapshot().path("runs").size());
                    String draining = send(resumed, "graceful worker drain");
                    awaitRun(resumed, "text.delta", draining);
                    cluster.stopGracefully(cluster.store.run(draining).owner());
                    awaitRun(resumed, "generation.completed", draining);
                    assertEquals("COMPLETED", cluster.store.run(draining).status());
                    assertEquals(5, resumed.snapshot().path("runs").size());
                }
            }
        }
    }
}
