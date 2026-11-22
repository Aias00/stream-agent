package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.context.TextTerms;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.*;

/** Opt-in Linux physical boundary. No production actions occur until explicitly wired/enabled. */
public final class EngineHostPoolDockerRuntime implements EngineHostPool.Runtime {
    private static final Set<String> SOURCES =
            Set.of(
                    "entrypoint.mjs",
                    "acp-worker.mjs",
                    "supervisor.mjs",
                    "group-guard.mjs",
                    "protocol.mjs",
                    "census.mjs",
                    "../engines/acpx-container-bridge.mjs");
    private static final Set<PosixFilePermission> PRIVATE =
            PosixFilePermissions.fromString("rwx------");
    private final EngineHostPoolSettings settings;
    private final ObjectMapper json;
    private final EngineHostPoolControl control;
    private final String daemon, sourceHash;
    private final Map<String, Map<Long, Proc>> baselines = new ConcurrentHashMap<>();
    private final Map<String, Lease> knownLeases = new ConcurrentHashMap<>();
    private final Map<String, Long> groups = new ConcurrentHashMap<>();
    private final Set<String> proven = ConcurrentHashMap.newKeySet();

    public EngineHostPoolDockerRuntime(EngineHostPoolSettings settings, ObjectMapper json)
            throws IOException {
        if (!settings.enabled()) throw new IllegalArgumentException("engine host pool is disabled");
        new EngineContainerIdentity(995, 995).requirePlatform();
        this.settings = settings;
        this.json = json;
        this.control = new EngineHostPoolControl(json);
        requireDirectory(settings.root());
        if (!settings.integrationDirectory().toRealPath().equals(settings.integrationDirectory()))
            throw new IOException("pool code path must be real");
        sourceHash = sourceHash();
        daemon = command(List.of("info", "--format", "{{.ID}}"), 5000).strip();
        if (!daemon.matches("[A-Za-z0-9_.:-]{1,128}"))
            throw new IOException("invalid daemon identity");
    }

    private Path bridgeSource() {
        return settings.integrationDirectory()
                .getParent()
                .resolve("engines/acpx-container-bridge.mjs");
    }

    public String daemon() {
        return daemon;
    }

    public String fingerprint() {
        return TextTerms.hash(settings.fingerprint() + "|" + sourceHash);
    }

    private String sourceHash() throws IOException {
        var manifest = new StringBuilder();
        for (String file : new TreeSet<>(SOURCES)) {
            Path p = settings.integrationDirectory().resolve(file).normalize();
            if (!p.toRealPath().equals(p)
                    || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(p) > 131072)
                throw new IOException("pool source missing or exceeds bound: " + file);
            manifest.append(file)
                    .append(':')
                    .append(TextTerms.hash(Files.readString(p)))
                    .append('\n');
        }
        return TextTerms.hash(manifest.toString());
    }

    private void boundary() throws IOException {
        if (!sourceHash.equals(sourceHash()))
            throw new IOException("immutable pool source changed");
        if (!daemon.equals(command(List.of("info", "--format", "{{.ID}}"), 5000).strip()))
            throw new IOException("pool daemon changed");
    }

    private Path root(Host h) {
        if (!h.id().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || h.generation() < 1
                || h.index() < 0
                || h.index() >= settings.maxHosts()
                || !h.poolId().equals(settings.poolId())
                || !h.partition().matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("invalid host path identity");
        return settings.hostRoot(h.id(), h.generation());
    }

    public String provision(Host h) throws IOException {
        boundary();
        if (!h.state().equals("PROVISIONING")
                || !h.container().isEmpty()
                || !h.daemon().equals(daemon)
                || !h.configHash().equals(fingerprint()))
            throw new IOException("host creation fenced");
        Path root = root(h);
        directory(root);
        directory(root.resolve("tasks"));
        directory(root.resolve("evidence"));
        for (int slot = 0; slot < settings.maxSlots(); slot++)
            directory(root.resolve("tasks").resolve(Integer.toString(slot)));
        var startup =
                json.createObjectNode()
                        .put("enabled", true)
                        .put("engine", "pi@1.5.2")
                        .put("resourceClass", "experimental-1g-v1")
                        .put("hostId", h.id())
                        .put("hostGeneration", Long.toString(h.generation()))
                        .put("partition", h.partition())
                        .put("maxSlots", settings.maxSlots())
                        .put("idleMs", settings.idleMs())
                        .put("maxAgeMs", settings.maxAgeMs())
                        .put("maxTasks", settings.maxTasks())
                        .put("node", settings.node())
                        .put("bridgeScript", settings.bridgeScript())
                        .put("runtimeModule", settings.runtimeModule());
        file(root.resolve("startup.json"), startup.toString());
        var args =
                new ArrayList<>(
                        List.of(
                                "create",
                                "--pull=never",
                                "--init",
                                "--name",
                                "sa-ep-" + h.id(),
                                "--network",
                                "none",
                                "--read-only",
                                "--user",
                                "995:995",
                                "--cap-drop",
                                "ALL",
                                "--security-opt",
                                "no-new-privileges:true",
                                "--pids-limit",
                                Integer.toString(settings.pidsLimit()),
                                "--memory",
                                Long.toString(settings.memoryBytes()),
                                "--memory-swap",
                                Long.toString(settings.memoryBytes()),
                                "--cpus",
                                "1",
                                "--log-driver",
                                "none",
                                "--ulimit",
                                "nofile=256:256",
                                "--tmpfs",
                                "/tmp:rw,nosuid,nodev,noexec,size=64m,mode=1777",
                                "--label",
                                "stream-agent.engine-pool=" + h.poolId(),
                                "--label",
                                "stream-agent.engine-host=" + h.id(),
                                "--label",
                                "stream-agent.engine-generation=" + h.generation(),
                                "--label",
                                "stream-agent.engine-partition=" + h.partition(),
                                "--label",
                                "stream-agent.engine-config=" + h.configHash(),
                                "--label",
                                "stream-agent.engine-daemon=" + TextTerms.hash(daemon),
                                "--mount",
                                "type=bind,src="
                                        + root
                                        + ",dst="
                                        + root
                                        + ",bind-propagation=rprivate",
                                "--mount",
                                "type=bind,src="
                                        + settings.integrationDirectory()
                                        + ",dst=/opt/engine-pool,readonly,bind-propagation=rprivate",
                                "--mount",
                                "type=bind,src="
                                        + bridgeSource()
                                        + ",dst="
                                        + settings.bridgeScript()
                                        + ",readonly,bind-propagation=rprivate",
                                "--entrypoint",
                                settings.node(),
                                settings.image(),
                                "/opt/engine-pool/entrypoint.mjs",
                                root.toString()));
        String id = command(args, 5000).strip();
        if (!id.matches("[a-f0-9]{64}")) throw new IOException("container create outcome UNKNOWN");
        file(
                root.resolve("created.json"),
                json.createObjectNode()
                        .put("container", id)
                        .put("daemon", daemon)
                        .put("generation", h.generation())
                        .toString());
        return id;
    }

    public void activate(Host h) throws IOException {
        verify(h, false);
        command(List.of("start", h.container()), 5000);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (Files.exists(root(h).resolve("control.sock"), LinkOption.NOFOLLOW_LINKS)) {
                var status = control.request(root(h), h, "status", null);
                if (!status.path("state").asText().equals("OPEN")
                        || !status.path("censusScope").asText().equals("LINUX_PID_NAMESPACE")
                        || !status.path("partition").asText().equals(h.partition()))
                    throw new IOException("host initial health unproved");
                verify(h, true);
                var rows = census(h);
                // Dedicated namespace: only init + fixed supervisor may exist before first launch.
                if (rows.size() != 2)
                    throw new IOException("host baseline process census unproved");
                var supervisor =
                        rows.stream()
                                .filter(
                                        r ->
                                                r.args()
                                                        .equals(
                                                                settings.node()
                                                                        + " /opt/engine-pool/entrypoint.mjs"
                                                                        + " "
                                                                        + root(h)))
                                .toList();
                if (supervisor.size() != 1) throw new IOException("fixed supervisor missing");
                baselines.put(
                        h.id(),
                        rows.stream()
                                .collect(
                                        java.util.stream.Collectors.toUnmodifiableMap(
                                                Proc::pid,
                                                java.util.function.Function.identity())));
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("activation interrupted", e);
            }
        }
        throw new IOException("host startup outcome UNKNOWN");
    }

    public AcpContainerEngine.BridgeConnection connect(
            Lease l, AcpContainerEngine.LaunchRequest request) throws IOException {
        Host h = l.host();
        verify(h, true);
        requireDirectory(root(h));
        Path task =
                root(h).resolve("tasks")
                        .resolve(Integer.toString(l.slot()))
                        .resolve(Long.toString(l.generation()));
        directory(task);
        directory(task.resolve("channels"));
        directory(task.resolve("workspace"));
        Path channels = task.resolve("channels");
        var relays = new ArrayList<EngineSocketRelay>();
        AcpContainerEngine.BridgeConnection data = null;
        try {
            relays.add(
                    new EngineSocketRelay(
                            channels.resolve("model.sock"), target(request.grant().baseUrl())));
            var manifest = json.createObjectNode();
            manifest.putObject("model")
                    .put("name", request.model())
                    .put("token", request.grant().token())
                    .put("basePath", URI.create(request.grant().baseUrl()).getPath());
            if (request.grant().protocol() != ProxyProtocol.OPENAI_CHAT)
                throw new IOException("Pi-first pool requires OpenAI Chat proxy protocol");
            if (request.toolServer() != null) {
                var tools = request.toolServer().manifest();
                relays.add(
                        new EngineSocketRelay(
                                channels.resolve("mcp.sock"), target((String) tools.get("url"))));
                var t = manifest.putObject("tools").put("token", (String) tools.get("token"));
                var names = t.putArray("names");
                request.allowedTools().stream()
                        .map(org.streamagent.domain.execution.EngineToolCalls::canonicalName)
                        .sorted()
                        .forEach(names::add);
            }
            file(channels.resolve("manifest.json"), manifest.toString());
            request.context().checkActive();
            knownLeases.put(l.id(), l);
            var started = control.request(root(h), h, "start", l);
            data = control.attach(root(h), started, l);
            var rows = census(h);
            String signature =
                    "/opt/engine-pool/group-guard.mjs "
                            + h.id()
                            + " "
                            + h.generation()
                            + " "
                            + l.slot()
                            + " "
                            + l.generation()
                            + " "
                            + l.runId();
            var guards = rows.stream().filter(r -> r.args().endsWith(signature)).toList();
            if (guards.size() != 1 || guards.getFirst().pid() != guards.getFirst().group())
                throw new IOException("per-lease guard census unproved");
            groups.put(l.id(), guards.getFirst().group());
            final var connection = data;
            return new AcpContainerEngine.BridgeConnection() {
                public InputStream input() {
                    return connection.input();
                }

                public OutputStream output() {
                    return connection.output();
                }

                public boolean isAlive() {
                    return connection.isAlive();
                }

                public String workingDirectory() {
                    return task.resolve("workspace").toString();
                }

                // Host endpoints never reach the container; the fixed worker substitutes its own
                // relays.
                public Map<String, String> modelEnvironment(Map<String, String> original) {
                    var copy = new HashMap<>(original);
                    for (String k :
                            List.of(
                                    "OPENAI_BASE_URL",
                                    "ANTHROPIC_BASE_URL",
                                    "GEMINI_BASE_URL",
                                    "GOOGLE_GEMINI_BASE_URL"))
                        if (copy.containsKey(k))
                            copy.put(k, "http://127.0.0.1:1" + URI.create(copy.get(k)).getPath());
                    return Map.copyOf(copy);
                }

                public Map<String, Object> toolManifest(Map<String, Object> original) {
                    return original == null
                            ? null
                            : Map.of(
                                    "url",
                                    "http://127.0.0.1:1/mcp",
                                    "token",
                                    original.get("token"));
                }

                public boolean stop(boolean force) {
                    close();
                    return false;
                }

                public void close() {
                    connection.close();
                    relays.forEach(EngineSocketRelay::close);
                    if (proven.remove(l.id()))
                        try {
                            delete(task, root(h));
                        } catch (IOException failure) {
                            throw new UncheckedIOException("task cleanup unproved", failure);
                        }
                }
            };
        } catch (IOException | RuntimeException failure) {
            if (data != null) data.close();
            relays.forEach(EngineSocketRelay::close);
            throw failure;
        }
    }

    public EngineHostPool.PhysicalReceipt stop(Lease l) throws IOException {
        Host h = l.host();
        verify(h, true);
        var receipt = control.request(root(h), h, "stop", l);
        if (!receipt.path("physicalOnly").isBoolean()
                || !receipt.path("physicalOnly").booleanValue()
                || !receipt.path("settlement").asText().equals("JAVA_AUTHORITY_REQUIRED")
                || receipt.path("slot").asInt(-1) != l.slot()
                || !receipt.path("runId").asText().equals(l.runId())
                || !receipt.path("leaseGeneration").asText().equals(Long.toString(l.generation()))
                || !receipt.path("partition").asText().equals(l.partition()))
            throw new IOException("physical receipt identity fenced");
        boolean clean = receipt.path("clean").isBoolean() && receipt.path("clean").booleanValue();
        var rows = census(h);
        Long targetGroup = groups.get(l.id());
        Map<Long, Proc> baseline = baselines.get(h.id());
        Set<Long> peers = new HashSet<>();
        for (var peer : knownLeases.values()) {
            if (peer.id().equals(l.id())
                    || !peer.host().id().equals(h.id())
                    || peer.host().generation() != h.generation()) continue;
            String signature =
                    "/opt/engine-pool/group-guard.mjs "
                            + h.id()
                            + " "
                            + h.generation()
                            + " "
                            + peer.slot()
                            + " "
                            + peer.generation()
                            + " "
                            + peer.runId();
            for (var row : rows)
                if (row.pid() == row.group() && row.args().endsWith(signature))
                    peers.add(row.group());
        }
        // Independent daemon process-group/tree census permits healthy peers, never signals a PID.
        if (targetGroup == null
                || baseline == null
                || rows.stream()
                        .anyMatch(
                                p ->
                                        p.group() == targetGroup
                                                || (!p.equals(baseline.get(p.pid()))
                                                        && !peers.contains(p.group()))))
            clean = false;
        var status = control.request(root(h), h, "status", null);
        if (!status.path("censusScope").asText().equals("LINUX_PID_NAMESPACE")) clean = false;
        String file = receipt.path("stderrFile").asText();
        if (!file.equals("stderr-" + l.slot() + ".log"))
            throw new IOException("forged stderr path");
        Path stderr = root(h).resolve(file);
        if (!Files.isRegularFile(stderr, LinkOption.NOFOLLOW_LINKS) || Files.size(stderr) > 65536)
            throw new IOException("stderr exceeds bound");
        byte[] bytes = Files.readAllBytes(stderr);
        String hash = sha(bytes);
        if (receipt.path("stderrBytes").asInt(-1) != bytes.length
                || !receipt.path("stderrSha256").asText().equals(hash))
            throw new IOException("stderr archive hash mismatch");
        // Archive before this slot is released/reused. Names are immutable lease UUIDs.
        file(root(h).resolve("evidence").resolve(l.id() + ".receipt.json"), receipt.toString());
        Path archivedStderr = root(h).resolve("evidence").resolve(l.id() + ".stderr");
        Files.write(archivedStderr, bytes, StandardOpenOption.CREATE_NEW);
        Files.setPosixFilePermissions(archivedStderr, PosixFilePermissions.fromString("rw-------"));
        if (clean) {
            proven.add(l.id());
            groups.remove(l.id());
            knownLeases.remove(l.id());
        }
        return new EngineHostPool.PhysicalReceipt(receipt.toString(), clean, bytes.length, hash);
    }

    public String health(Host h) throws IOException {
        verify(h, true);
        var value = control.request(root(h), h, "status", null);
        String state = value.path("state").asText();
        if (!Set.of("OPEN", "DRAINING", "QUARANTINED").contains(state)
                || !value.path("partition").asText().equals(h.partition())
                || !value.path("censusScope").asText().equals("LINUX_PID_NAMESPACE"))
            throw new IOException("host health unproved");
        return state;
    }

    public void drain(Host h) throws IOException {
        verify(h, true);
        control.request(root(h), h, "drain", null);
    }

    public String dispose(Host h) throws IOException {
        verify(h, true);
        var rows = census(h);
        Map<Long, Proc> baseline = baselines.get(h.id());
        if (baseline == null || rows.stream().anyMatch(p -> !p.equals(baseline.get(p.pid()))))
            throw new IOException("host disposal has live or unproved peers");
        command(List.of("rm", "-f", h.container()), 5000);
        // Query the same daemon by exact immutable ID twice; no names, prefixes, prune or broad rm.
        for (int i = 0; i < 2; i++) {
            boundary();
            if (!command(
                            List.of(
                                    "ps",
                                    "-a",
                                    "--no-trunc",
                                    "--filter",
                                    "id=" + h.container(),
                                    "--format",
                                    "{{.ID}}"),
                            3000)
                    .strip()
                    .isEmpty()) throw new IOException("host absence unproved");
        }
        String proof =
                TextTerms.hash(
                        daemon
                                + "|"
                                + h.container()
                                + "|"
                                + h.id()
                                + "|"
                                + h.generation()
                                + "|absent-twice");
        // Retain bounded per-host diagnostics privately, remove stale control/task/runtime paths.
        Path archives = settings.root().resolve("archive");
        if (!Files.exists(archives, LinkOption.NOFOLLOW_LINKS)) directory(archives);
        requireDirectory(archives);
        Path archive = archives.resolve(h.id());
        Files.move(root(h).resolve("evidence"), archive);
        file(
                archive.resolve("disposed.json"),
                json.createObjectNode()
                        .put("container", h.container())
                        .put("absenceHash", proof)
                        .toString());
        deleteHostRoot(h);
        baselines.remove(h.id());
        return proof;
    }

    private void verify(Host h, boolean running) throws IOException {
        boundary();
        if (!h.daemon().equals(daemon)
                || !h.configHash().equals(fingerprint())
                || !h.container().matches("[a-f0-9]{64}"))
            throw new IOException("host physical identity fenced");
        var values = json.readTree(command(List.of("inspect", h.container()), 5000));
        if (!values.isArray() || values.size() != 1)
            throw new IOException("host inspect ambiguous");
        verifySpec(values.get(0), h, settings, running);
    }

    /**
     * Independently checks immutable resources; intentionally separate from legacy 512 MiB verify.
     */
    public static void verifySpec(
            JsonNode value, Host h, EngineHostPoolSettings settings, boolean running)
            throws IOException {
        JsonNode host = value.path("HostConfig"),
                config = value.path("Config"),
                labels = config.path("Labels"),
                state = value.path("State");
        var expected =
                Map.of(
                        "stream-agent.engine-pool",
                        h.poolId(),
                        "stream-agent.engine-host",
                        h.id(),
                        "stream-agent.engine-generation",
                        Long.toString(h.generation()),
                        "stream-agent.engine-partition",
                        h.partition(),
                        "stream-agent.engine-config",
                        h.configHash(),
                        "stream-agent.engine-daemon",
                        TextTerms.hash(h.daemon()));
        boolean good =
                value.path("Id").asText().equals(h.container())
                        && value.path("Image").asText().equals(settings.image())
                        && config.path("User").asText().equals("995:995")
                        && host.path("ReadonlyRootfs").asBoolean()
                        && host.path("Init").asBoolean()
                        && host.path("NetworkMode").asText().equals("none")
                        && host.path("PidMode").asText().isEmpty()
                        && host.path("IpcMode").asText().equals("private")
                        && host.path("Privileged").isBoolean()
                        && !host.path("Privileged").asBoolean()
                        && host.path("Memory").asLong() == settings.memoryBytes()
                        && host.path("MemorySwap").asLong() == settings.memoryBytes()
                        && host.path("NanoCpus").asLong() == 1000000000L
                        && host.path("PidsLimit").asInt() == settings.pidsLimit()
                        && host.path("LogConfig").path("Type").asText().equals("none")
                        && host.path("CapAdd").size() == 0
                        && host.path("Devices").size() == 0
                        && host.path("DeviceRequests").size() == 0
                        && host.path("RestartPolicy").path("Name").asText().equals("no")
                        && value.path("RestartCount").asInt(-1) == 0
                        && !state.path("OOMKilled").asBoolean()
                        && (!running || state.path("Running").asBoolean())
                        && host.path("CapDrop").isArray()
                        && host.path("CapDrop").size() == 1
                        && host.path("CapDrop").get(0).asText().equals("ALL")
                        && host.path("Ulimits").isArray()
                        && host.path("Ulimits").size() == 1
                        && host.path("Ulimits").get(0).path("Name").asText().equals("nofile")
                        && host.path("Ulimits").get(0).path("Soft").asInt() == 256
                        && host.path("Ulimits").get(0).path("Hard").asInt() == 256
                        && host.path("SecurityOpt").isArray()
                        && host.path("SecurityOpt").size() == 1
                        && host.path("SecurityOpt").get(0).asText().equals("no-new-privileges:true")
                        && host.path("Tmpfs").size() == 1
                        && host.path("Tmpfs")
                                .path("/tmp")
                                .asText()
                                .equals("rw,nosuid,nodev,noexec,size=64m,mode=1777");
        for (var e : expected.entrySet())
            good &= labels.path(e.getKey()).asText().equals(e.getValue());
        var command = jsonStrings(config.path("Cmd"));
        var entrypoint = jsonStrings(config.path("Entrypoint"));
        good &=
                entrypoint.equals(List.of(settings.node()))
                        && command.equals(
                                List.of(
                                        "/opt/engine-pool/entrypoint.mjs",
                                        settings.hostRoot(h.id(), h.generation()).toString()));
        var mounts = value.path("Mounts");
        good &= mounts.isArray() && mounts.size() == 3;
        var destinations = new HashSet<String>();
        for (var m : mounts) {
            String destination = m.path("Destination").asText();
            destinations.add(destination);
            boolean data = destination.equals(settings.hostRoot(h.id(), h.generation()).toString());
            good &=
                    m.path("Type").asText().equals("bind")
                            && m.path("Propagation").asText().equals("rprivate")
                            && m.path("RW").asBoolean() == data
                            && m.path("Source")
                                    .asText()
                                    .equals(
                                            data
                                                    ? settings.hostRoot(h.id(), h.generation())
                                                            .toString()
                                                    : destination.equals("/opt/engine-pool")
                                                            ? settings.integrationDirectory()
                                                                    .toString()
                                                            : settings.integrationDirectory()
                                                                    .getParent()
                                                                    .resolve(
                                                                            "engines/acpx-container-bridge.mjs")
                                                                    .toString())
                            && (data
                                    || destination.equals("/opt/engine-pool")
                                    || destination.equals(settings.bridgeScript()));
        }
        good &= destinations.size() == 3;
        if (!good) throw new IOException("engine host immutable resource/configuration drift");
    }

    private static List<String> jsonStrings(JsonNode n) {
        var result = new ArrayList<String>();
        if (n.isArray()) n.forEach(v -> result.add(v.asText()));
        return result;
    }

    private record Proc(long pid, long parent, long group, String args) {}

    private List<Proc> census(Host h) throws IOException {
        String bytes =
                command(List.of("top", h.container(), "-eww", "-o", "pid,ppid,pgid,args"), 3000);
        var lines = bytes.lines().toList();
        if (lines.size() < 2 || lines.size() > 129)
            throw new IOException("daemon process census exceeds bound");
        var rows = new ArrayList<Proc>();
        var ids = new HashSet<Long>();
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.strip().split("\\s+", 4);
            try {
                if (f.length != 4) throw new NumberFormatException();
                long pid = Long.parseLong(f[0]),
                        parent = Long.parseLong(f[1]),
                        group = Long.parseLong(f[2]);
                if (pid <= 0 || parent < 0 || group <= 0 || !ids.add(pid))
                    throw new NumberFormatException();
                rows.add(new Proc(pid, parent, group, f[3]));
            } catch (NumberFormatException e) {
                throw new IOException("ambiguous process census", e);
            }
        }
        return rows;
    }

    private static InetSocketAddress target(String url) {
        URI u = URI.create(url);
        if (!u.getScheme().equals("http") || !u.getHost().equals("127.0.0.1") || u.getPort() < 1)
            throw new IllegalArgumentException("fixed loopback grant required");
        return new InetSocketAddress("127.0.0.1", u.getPort());
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void directory(Path p) throws IOException {
        Files.createDirectory(p, PosixFilePermissions.asFileAttribute(PRIVATE));
        requireDirectory(p);
    }

    private static void requireDirectory(Path p) throws IOException {
        if (!p.isAbsolute()
                || !p.toRealPath().equals(p.normalize())
                || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(p).equals(PRIVATE)
                || (int) Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS) != 995)
            throw new IOException("engine pool directory boundary invalid");
    }

    private static void file(Path p, String text) throws IOException {
        Files.writeString(p, text, StandardOpenOption.CREATE_NEW);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
    }

    private static void delete(Path p, Path root) throws IOException {
        if (!p.normalize().startsWith(root.resolve("tasks")) || p.equals(root.resolve("tasks")))
            throw new IOException("task delete boundary");
        Files.walkFileTree(
                p,
                new SimpleFileVisitor<Path>() {
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a)
                            throws IOException {
                        Files.delete(f);
                        return FileVisitResult.CONTINUE;
                    }

                    public FileVisitResult postVisitDirectory(Path d, IOException e)
                            throws IOException {
                        if (e != null) throw e;
                        Files.delete(d);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private void deleteHostRoot(Host h) throws IOException {
        Path path = root(h);
        requireDirectory(path);
        // Exact generation-derived root only, with no symlink traversal or broad sibling cleanup.
        Files.walkFileTree(
                path,
                new SimpleFileVisitor<Path>() {
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    public FileVisitResult postVisitDirectory(Path directory, IOException error)
                            throws IOException {
                        if (error != null) throw error;
                        Files.delete(directory);
                        return FileVisitResult.CONTINUE;
                    }
                });
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("owned host root absence unproved");
    }

    private String command(List<String> args, long timeout) throws IOException {
        var command = new ArrayList<String>();
        command.add(settings.docker());
        command.addAll(args);
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/local/bin:/usr/bin:/bin");
        builder.environment().put("HOME", settings.root().toString());
        builder.environment().put("DOCKER_HOST", "unix:///var/run/docker.sock");
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            var read =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    byte[] b = process.getInputStream().readNBytes(65537);
                                    if (b.length > 65536)
                                        throw new IOException("Docker metadata bound");
                                    return b;
                                } catch (IOException e) {
                                    throw new CompletionException(e);
                                }
                            },
                            ThreadPerTask.EXECUTOR);
            if (!process.waitFor(timeout, TimeUnit.MILLISECONDS) || process.exitValue() != 0)
                throw new IOException("exact Docker operation failed");
            return new String(
                    read.get(timeout, TimeUnit.MILLISECONDS),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Docker operation interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Docker metadata unavailable", e);
        } finally {
            process.destroyForcibly();
            process.getInputStream().close();
        }
    }

    private static final class ThreadPerTask {
        static final Executor EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    }
}
