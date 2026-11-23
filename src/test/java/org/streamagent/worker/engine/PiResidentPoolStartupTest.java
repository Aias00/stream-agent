package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.infrastructure.persistence.DurableStore;

class PiResidentPoolStartupTest {
    private static final String ID = "a".repeat(64);
    private static final String IMAGE = "sha256:" + "b".repeat(64);
    private static final String DAEMON = "fixture-daemon";
    private static final String HEALTHY = "{\"v\":1,\"healthy\":true,\"active\":null,\"last\":null}";
    private static final String UNHEALTHY = "{\"v\":1,\"healthy\":false,\"active\":null,\"last\":null}";
    private static final String PRIVATE_ERROR = "fixture-private-docker-error";
    private static final Set<String> TOOLS = Set.of("read");

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicBoolean runOwned = new AtomicBoolean(true);
    private final ExecutionCancellation cancellation = new ExecutionCancellation();
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicInteger stops = new AtomicInteger();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(PiResidentPool.class);
    private final DurableStore.Run run = run(UUID.randomUUID().toString(), UUID.randomUUID().toString());
    private Path root;
    private Path fixture;
    private Path neighbor;
    private int uid;
    private int socketUid = 995;
    private JdbcTemplate db;
    private PiResidentPool pool;
    private MockedStatic<Files> ownership;
    private Thread fixtureThread;
    private FutureTask<Void> fixtureResult;

    @BeforeEach
    void setup() throws IOException {
        root = Files.createTempDirectory(Path.of("/tmp").toRealPath(), "pp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        fixture = Files.createDirectory(root.resolve("fixture"));
        neighbor = Files.createDirectory(root.resolve("p-untouched"));
        Files.writeString(neighbor.resolve("marker"), "untouched");
        uid = (int) Files.getAttribute(root, "unix:uid");
        // Emulate only the Worker UID for non-995 build hosts. Use actual Unix socket type,
        // permissions, path ownership checks, and socket traffic in the production path.
        ownership = mockStatic(Files.class, call -> {
            Object value = call.callRealMethod();
            String method = call.getMethod().getName();
            if (!method.equals("getAttribute") && !method.equals("readAttributes")) return value;
            Path path = call.getArgument(0);
            if (!path.startsWith(root)) return value;
            if (method.equals("getAttribute") && "unix:uid".equals(call.getArgument(1))
                    && Integer.valueOf(uid).equals(value)) return 995;
            if (method.equals("readAttributes") && "unix:uid,mode".equals(call.getArgument(1))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> actual = (Map<String, Object>) value;
                if (Integer.valueOf(uid).equals(actual.get("uid"))) {
                    var adjusted = new HashMap<>(actual);
                    adjusted.put("uid", socketUid);
                    return adjusted;
                }
            }
            return value;
        });
        var data = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(data);
        db.execute("CREATE TABLE agent_run(run_id VARCHAR(36) PRIMARY KEY)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V116__pi_resident_pool.sql"))
                .execute(data);
        db.execute("CREATE TABLE agent_session(session_id VARCHAR(36),tenant_id VARCHAR(36))");
        db.execute("CREATE TABLE agent_api_task(session_id VARCHAR(36),client_id VARCHAR(36),"
                + "capability_id VARCHAR(36),capability_version INT,definition_json VARCHAR(200))");
        db.execute("CREATE TABLE agent_api_client(client_id VARCHAR(36),revision INT,"
                + "grants_json VARCHAR(200),scopes_json VARCHAR(200))");
        db.update("INSERT INTO agent_session VALUES(?,?)", run.sessionId(), "test-tenant");
        var store = mock(DurableStore.class);
        when(store.now()).thenAnswer(invocation -> System.currentTimeMillis());
        when(store.active(any())).thenAnswer(invocation -> runOwned.get());
        when(store.fenced(any(), any())).thenAnswer(invocation -> {
            if (!runOwned.get()) return false;
            invocation.getArgument(1, Runnable.class).run();
            return true;
        });
        var identity = spy(new EngineContainerIdentity(995, 995));
        doNothing().when(identity).requirePlatform();

        Path docker = fixture.resolve("docker-fixture");
        Files.writeString(docker, """
                #!/bin/sh
                set -eu
                cd "$(dirname "$0")"
                echo "$*" >> calls
                id='%s'
                case "$1" in
                  info) echo '%s' ;;
                  create)
                    printf '%%s\\n' "$@" > args.new
                    mv args.new args
                    touch exists
                    echo "$id"
                    ;;
                  inspect)
                    test -f exists
                    test "$2" = "$id"
                    if [ -f started ]; then cat after.json; else
                      while [ ! -f before.json ]; do sleep 0.01; done
                      cat before.json
                    fi
                    ;;
                  start)
                    test "$2" = "$id"
                    touch started
                    test ! -f reject-start
                    ;;
                  ps)
                    test "$*" = "ps -a --no-trunc --filter id=$id --format {{.ID}}"
                    if [ -f exists ]; then echo "$id"; fi
                    ;;
                  rm)
                    test "$*" = "rm -f $id"
                    rm exists
                    ;;
                  top)
                    test "$*" = "top $id -eo pid"
                    printf 'PID\\n1\\n7\\n'
                    ;;
                  *) exit 91 ;;
                esac
                """.formatted(ID, DAEMON));
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
        logs.start();
        logger.addAppender(logs);
        pool = new PiResidentPool(db, store, json,
                new PiPoolSettings("test-pool", root, docker.toString(), IMAGE, "test",
                        1, 600_000, 10, 600_000, false), identity);
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            if (pool != null) pool.close();
            if (fixtureThread != null) {
                fixtureThread.interrupt();
                fixtureThread.join(2000);
                assertFalse(fixtureThread.isAlive());
                fixtureResult.get(200, TimeUnit.MILLISECONDS);
            }
        } finally {
            if (ownership != null) ownership.close();
            logger.detachAppender(logs);
            logs.stop();
            if (root != null) {
                try (var paths = Files.walk(root)) {
                    for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                        Files.deleteIfExists(path);
                }
            }
        }
    }

    @Test
    void healthyLeaseKeepsExistingSettlementAndDoesNotRelaunchOnReuse() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> HEALTHY));
        var lease = acquire();
        assertEquals(ID, lease.slot().container());
        assertEquals("PREPARED", leaseState());
        assertTrue(probes.get() >= 1);
        assertEquals(PosixFilePermissions.fromString("rwx------"),
                Files.getPosixFilePermissions(lease.slot().root()));
        assertEquals(PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(lease.slot().root().resolve("control.sock")));

        var process = pool.launch(lease);
        try {
            assertEquals("RUNNING", leaseState());
            assertFalse(pool.stopChild(lease)); // Wrong generation in the first receipt.
            assertTrue(pool.stopChild(lease));
        } finally {
            process.destroy();
        }
        assertTrue(pool.release(lease));
        assertTrue(pool.cleaned(lease));

        var nextRun = run(UUID.randomUUID().toString(), run.sessionId());
        var next = pool.acquire(nextRun, context(nextRun, Duration.ofSeconds(20)), TOOLS);
        assertEquals(lease.slot().generation(), next.slot().generation());
        assertEquals(lease.slot().leaseGeneration() + 1, next.slot().leaseGeneration());
        assertThrows(IOException.class, () -> pool.release(lease));
        pool.quarantine(lease);
        assertEquals(next.physical(), pool.slots().getFirst().physical());
        assertEquals(1, commands("create"));
        assertEquals(1, commands("start"));
        assertEquals(0, commands("rm"));
        assertNeighbor();
    }

    @Test
    void waitsBeyondLegacyLoopForSocketPermissionsAndHealthyStatus() throws Exception {
        supervise(true, true, false, 0, socket -> {
            Thread.sleep(2700);
            serve(socket, 0700, n -> n == 1 ? UNHEALTHY : HEALTHY);
        });
        var lease = acquire();
        assertEquals(2, probes.get());
        assertEquals(1, commands("create"));
        assertEquals(1, commands("start"));
        assertEquals(0, commands("rm"));
        assertEquals("PREPARED", leaseState());
        assertEquals(ID, lease.slot().container());
    }

    @Test
    void logsEarlyExitBeforeRemovingOwnedContainer() throws Exception {
        supervise(true, false, false, 23, socket -> {});
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("observation=container_stopped_or_restarted", "running=false",
                "oom_killed=false", "exit_code=23");
        assertCleaned();
    }

    @Test
    void distinguishesOomFromEarlyExit() throws Exception {
        supervise(true, false, true, 137, socket -> {});
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("observation=container_oom", "oom_killed=true", "exit_code=137");
        assertCleaned();
    }

    @Test
    void inspectsOwnedStateAfterDockerStartFailure() throws Exception {
        Files.createFile(fixture.resolve("reject-start"));
        supervise(true, false, false, 126, socket -> {});
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("phase=start", "running=false", "exit_code=126", "docker_state_error=true");
        assertCleaned();
    }

    @Test
    void neverTreatsMissingSocketAsReadyAndBoundsTheStartup() throws Exception {
        supervise(true, true, false, 0, socket -> {});
        long began = System.nanoTime();
        assertThrows(IOException.class, this::acquire);
        assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(16));
        assertDiagnostic("outcome=deadline", "observation=socket_missing", "running=true");
        assertCleaned();
    }

    @Test
    void rejectsARegularFileAtTheSocketPath() throws Exception {
        supervise(true, true, false, 0, socket -> {
            Files.createFile(socket, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
        });
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("observation=socket_boundary", "running=true");
        assertCleaned();
    }

    @Test
    void rejectsSymlinkAtSocketPathWithoutFollowingItForCleanup() throws Exception {
        supervise(true, true, false, 0, socket -> Files.createSymbolicLink(socket, neighbor));
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("observation=socket_boundary");
        assertCleaned();
    }

    @Test
    void rejectsAValidSocketWithWrongOwner() throws Exception {
        socketUid = 996;
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> HEALTHY));
        assertThrows(IOException.class, this::acquire);
        assertEquals(0, probes.get());
        assertDiagnostic("observation=socket_boundary");
        assertCleaned();
    }

    @Test
    void rejectsAnOverlyPermissiveSocketBeforeProtocolTraffic() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0666, n -> HEALTHY));
        assertThrows(IOException.class, this::acquire);
        assertEquals(0, probes.get());
        assertDiagnostic("observation=socket_boundary");
        assertCleaned();
    }

    @Test
    void rejectsMalformedStatusWithoutLoggingThePayload() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> "fixture-private-response"));
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("observation=invalid_status");
        assertCleaned();
    }

    @Test
    void rejectsAStatusWithoutAnExplicitIdleState() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600,
                n -> "{\"v\":1,\"healthy\":true,\"last\":null}"));
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("observation=invalid_status");
        assertCleaned();
    }

    @Test
    void doesNotTrustHealthyReplyAfterCancellation() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> {
            cancellation.cancel();
            return HEALTHY;
        }));
        assertThrows(CancellationException.class, this::acquire);
        assertEquals(1, probes.get());
        assertDiagnostic("outcome=cancelled_or_fenced");
        assertCleaned();
    }

    @Test
    void runFenceIsRevalidatedAfterAHealthyReply() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> {
            runOwned.set(false);
            return HEALTHY;
        }));
        assertThrows(CancellationException.class, this::acquire);
        assertEquals(1, probes.get());
        assertDiagnostic("outcome=cancelled_or_fenced");
        assertCleaned();
    }

    @Test
    void slotLeaseFenceIsRevalidatedAfterAHealthyReply() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> {
            db.update("UPDATE agent_pi_pool_slot SET physical_id=?", UUID.randomUUID().toString());
            return HEALTHY;
        }));
        assertThrows(CancellationException.class, this::acquire);
        assertDiagnostic("outcome=cancelled_or_fenced");
        assertEquals("LEASED", pool.slots().getFirst().state());
        assertEquals("PREPARED", leaseState());
        assertEquals(0, commands("rm"));
        assertNeighbor();
    }

    @Test
    void contextDeadlineBoundsAStalledControlSocket() throws Exception {
        supervise(true, true, false, 0, socket -> serve(socket, 0600, n -> null));
        long began = System.nanoTime();
        assertThrows(CancellationException.class,
                () -> pool.acquire(run, context(run, Duration.ofMillis(1600)), TOOLS));
        assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(4));
        assertTrue(probes.get() >= 1);
        assertDiagnostic("outcome=cancelled_or_fenced", "observation=status_unavailable");
        assertCleaned();
    }

    @Test
    void wrongContainerIdentityIsNeitherStartedNorRemoved() throws Exception {
        supervise(false, true, false, 0, socket -> fail("foreign container was started"));
        assertThrows(IOException.class, this::acquire);
        assertDiagnostic("phase=verify_identity");
        assertEquals(0, commands("start"));
        assertEquals(0, commands("rm"));
        assertEquals("QUARANTINED", pool.slots().getFirst().state());
        assertEquals("UNKNOWN", leaseState());
        assertTrue(Files.isDirectory(pool.slots().getFirst().root()));
        assertNeighbor();
    }

    private static DurableStore.Run run(String id, String session) {
        return new DurableStore.Run(id, session, "command", "RUNNING", "", null, "",
                1, "worker", Long.MAX_VALUE);
    }

    private ExecutionContext context(DurableStore.Run current, Duration duration) {
        return new ExecutionContext(current.id(), current.sessionId(), current.epoch(), "",
                cancellation, System.nanoTime() + duration.toNanos(), () -> {
                    if (!runOwned.get()) throw new CancellationException("fixture run fenced");
                });
    }

    private PiResidentPool.Lease acquire() throws IOException {
        return pool.acquire(run, context(run, Duration.ofSeconds(20)), TOOLS);
    }

    private long commands(String command) throws IOException {
        try (var lines = Files.lines(fixture.resolve("calls"))) {
            return lines.filter(line -> line.startsWith(command + " ") || line.equals(command)).count();
        }
    }

    private String leaseState() {
        return db.queryForObject("SELECT state FROM agent_pi_pool_lease WHERE run_id=?",
                String.class, run.id());
    }

    private void assertCleaned() throws IOException {
        assertEquals("CLEANED", leaseState());
        assertEquals("EMPTY", pool.slots().getFirst().state());
        assertEquals(1, commands("create"));
        assertEquals(1, commands("rm"));
        try (var paths = Files.list(root)) {
            assertEquals(List.of("fixture", "p-untouched"),
                    paths.map(p -> p.getFileName().toString()).sorted().toList());
        }
        assertNeighbor();
    }

    private void assertNeighbor() throws IOException {
        assertEquals("untouched", Files.readString(neighbor.resolve("marker")));
    }

    private void assertDiagnostic(String... fragments) {
        var events = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        var event = events.stream().filter(line -> line.contains("run_id=" + run.id())).findFirst().orElseThrow();
        for (String fragment : fragments) assertTrue(event.contains(fragment), event);
        assertFalse(event.contains(PRIVATE_ERROR), event);
        assertFalse(event.contains("fixture-private-response"), event);
        assertFalse(event.contains(root.toString()), event);
    }

    @FunctionalInterface
    private interface SocketFixture {
        void run(Path socket) throws Exception;
    }

    private void supervise(boolean correctIdentity, boolean running, boolean oom, int exit,
            SocketFixture control) {
        fixtureResult = new FutureTask<>(() -> {
            try {
                awaitFile(fixture.resolve("args"));
                List<String> args = Files.readAllLines(fixture.resolve("args"));
                var container = json.createObjectNode().put("Id", ID).put("Image", IMAGE)
                        .put("RestartCount", 0);
                var config = container.putObject("Config").put("User", option(args, "--user"));
                var labels = config.putObject("Labels");
                for (int i = 0; i + 1 < args.size(); i++) {
                    if (!args.get(i).equals("--label")) continue;
                    String[] label = args.get(i + 1).split("=", 2);
                    labels.put(label[0], label[1]);
                }
                if (!correctIdentity) labels.put("stream-agent.pool-partition", "foreign");
                String mount = option(args, "--mount");
                Path slotRoot = Path.of(mount.substring("type=bind,src=".length(), mount.indexOf(",dst=")));
                container.putArray("Mounts").addObject().put("Destination", "/slot").put("Type", "bind")
                        .put("Source", slotRoot.toString()).put("RW", true).put("Propagation", "rprivate");
                var host = container.putObject("HostConfig").put("NetworkMode", option(args, "--network"))
                        .put("ReadonlyRootfs", args.contains("--read-only"))
                        .put("Init", args.contains("--init"))
                        .put("Memory", Long.parseLong(option(args, "--memory").replace("m", "")) << 20)
                        .put("MemorySwap", Long.parseLong(option(args, "--memory-swap").replace("m", "")) << 20)
                        .put("PidsLimit", Integer.parseInt(option(args, "--pids-limit")))
                        .put("NanoCpus", Long.parseLong(option(args, "--cpus")) * 1_000_000_000L);
                host.putArray("CapDrop").add(option(args, "--cap-drop"));
                host.putArray("SecurityOpt").add(option(args, "--security-opt"));
                container.putObject("State").put("Running", running).put("OOMKilled", oom)
                        .put("ExitCode", exit).put("Error", exit == 126 ? PRIVATE_ERROR : "");
                writeInspect("after.json", container);
                container.putObject("State").put("Running", false).put("OOMKilled", false).put("ExitCode", 0);
                writeInspect("before.json", container);
                awaitFile(fixture.resolve("started"));
                control.run(slotRoot.resolve("control.sock"));
            } catch (InterruptedException | java.nio.channels.ClosedByInterruptException stopped) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        fixtureThread = Thread.ofVirtual().start(fixtureResult);
    }

    private void writeInspect(String name, JsonNode container) throws IOException {
        Path temp = fixture.resolve(name + ".new");
        Files.writeString(temp, json.createArrayNode().add(container).toString());
        Files.move(temp, fixture.resolve(name));
    }

    private static void awaitFile(Path file) throws InterruptedException {
        while (Files.notExists(file)) Thread.sleep(5);
    }

    private static String option(List<String> args, String name) {
        int i = args.indexOf(name);
        assertTrue(i >= 0 && i + 1 < args.size(), "missing Docker option " + name);
        return args.get(i + 1);
    }

    private void serve(Path path, int mode, java.util.function.IntFunction<String> status) throws Exception {
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            // Move the bound socket into place only after setting its initial test permissions.
            Path pending = path.resolveSibling("pending.sock");
            server.bind(UnixDomainSocketAddress.of(pending));
            Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString(switch (mode) {
                case 0600 -> "rw-------";
                case 0700 -> "rwx------";
                case 0666 -> "rw-rw-rw-";
                default -> throw new AssertionError(mode);
            }));
            Files.move(pending, path);
            if (mode == 0700) {
                Thread.sleep(350);
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            }
            while (!Thread.currentThread().isInterrupted()) {
                try (var connection = server.accept()) {
                    respond(connection, status);
                }
            }
        }
    }

    private void respond(SocketChannel socket, java.util.function.IntFunction<String> status) throws Exception {
        var reader = new BufferedReader(new InputStreamReader(
                java.nio.channels.Channels.newInputStream(socket), StandardCharsets.UTF_8));
        String line = reader.readLine();
        if (line == null) return;
        JsonNode request = json.readTree(line);
        assertEquals(1, request.path("v").intValue());
        assertTrue(request.path("physical").asText().matches("[a-f0-9-]{36}"));
        assertTrue(request.path("generation").asText().matches("[1-9][0-9]*"));
        String reply = switch (request.path("op").asText()) {
            case "status" -> status.apply(probes.incrementAndGet());
            case "start" -> "";
            case "stop" -> json.createObjectNode().put("clean", true)
                    .put("physical", request.path("physical").asText())
                    .put("generation", stops.incrementAndGet() == 1 ? "99" : request.path("generation").asText())
                    .toString();
            default -> throw new AssertionError("unexpected control request");
        };
        if (reply == null) {
            assertEquals(-1, reader.read()); // Timeout must close the stalled client.
        } else {
            var bytes = ByteBuffer.wrap((reply + "\n").getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) socket.write(bytes);
        }
    }
}
