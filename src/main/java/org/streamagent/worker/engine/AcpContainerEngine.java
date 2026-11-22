package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.execution.EngineToolPolicy;
import org.streamagent.domain.execution.ExecutionCapabilities;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.execution.ExecutionEngine;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelFailure;
import org.streamagent.domain.model.ModelSettings;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Engine-agnostic ACP {@link ExecutionEngine} powered by {@code Aias00/acpx} through {@code
 * integrations/engines/acpx-container-bridge.mjs} and four-layer host settlement ({@link
 * AcpSettlementVerifier}).
 *
 * <p>Supports any version-pinned {@link AcpEngineProfile} ({@code pi}, {@code opencode}, {@code
 * codex}, {@code claude-code}, {@code gemini-cli}) without engine-private RPC extensions.
 */
public final class AcpContainerEngine implements ExecutionEngine {
    private static final Logger LOG = LoggerFactory.getLogger(AcpContainerEngine.class);
    private static final int EVENT_QUEUE_CAPACITY = 64;

    public record LaunchRequest(
            AcpEngineProfile profile,
            Path runDirectory,
            String model,
            RunModelProxy.Grant grant,
            EngineToolServer toolServer,
            Set<String> allowedTools,
            ExecutionContext context) {}

    public interface BridgeConnection extends AutoCloseable {
        InputStream input();

        OutputStream output();

        boolean isAlive();

        /** True only when the physical bridge process / socket is confirmed stopped. */
        boolean stop(boolean force);

        default EngineEvent.Code exitFailure() {
            return EngineEvent.Code.EXITED;
        }

        default List<String> agentCommandOverride() {
            return List.of();
        }

        /** Container transport substitutes only its deployment-owned per-lease workspace. */
        default String workingDirectory() {
            return null;
        }

        default Map<String, String> modelEnvironment(Map<String, String> original) {
            return original;
        }

        default Map<String, Object> toolManifest(Map<String, Object> original) {
            return original;
        }

        /**
         * Physical transports may add durable run/lease fencing; evidence still uses all four
         * layers.
         */
        default boolean authorizeSettlement(AcpSettlementVerifier.Evidence evidence) {
            return true;
        }

        @Override
        void close();
    }

    @FunctionalInterface
    public interface BridgeTransport {
        BridgeConnection open(LaunchRequest request) throws IOException;

        /**
         * Launches {@code acpx-container-bridge.mjs --stdio} as a local isolated child process with
         * a scrubbed environment (zero host API keys).
         */
        static BridgeTransport localNodeBridge(
                Path nodeBinary,
                Path bridgeScript,
                Path acpxRuntimeModule,
                List<String> agentCommandOverride) {
            Objects.requireNonNull(nodeBinary, "nodeBinary");
            Objects.requireNonNull(bridgeScript, "bridgeScript");
            final var overrideCopy =
                    agentCommandOverride == null
                            ? List.<String>of()
                            : List.copyOf(agentCommandOverride);
            return request -> {
                var command = new ArrayList<String>();
                command.add(nodeBinary.toString());
                command.add(bridgeScript.toString());
                command.add("--stdio");
                if (!overrideCopy.isEmpty()) command.add("--allow-command-override");
                var builder =
                        new ProcessBuilder(command)
                                .directory(request.runDirectory().toFile())
                                .redirectError(ProcessBuilder.Redirect.DISCARD);
                builder.environment().clear();
                builder.environment().put("HOME", request.runDirectory().toString());
                String hostPath = System.getenv("PATH");
                if (hostPath != null && !hostPath.isBlank())
                    builder.environment().put("PATH", hostPath);
                if (acpxRuntimeModule != null)
                    builder.environment()
                            .put(
                                    "ACPX_RUNTIME_MODULE",
                                    acpxRuntimeModule.toAbsolutePath().toString());
                Process process = builder.start();
                return new ProcessBridgeConnection(process, overrideCopy);
            };
        }

        /**
         * Connects to a container-hosted {@code acpx-container-bridge.mjs --socket} Unix socket.
         */
        static BridgeTransport unixSocket(Path socketPath) {
            Objects.requireNonNull(socketPath, "socketPath");
            return request -> {
                SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                channel.connect(UnixDomainSocketAddress.of(socketPath));
                return new UnixSocketBridgeConnection(channel);
            };
        }
    }

    private static final class ProcessBridgeConnection implements BridgeConnection {
        private final Process process;
        private final List<String> override;

        ProcessBridgeConnection(Process process, List<String> override) {
            this.process = process;
            this.override = override;
        }

        @Override
        public InputStream input() {
            return process.getInputStream();
        }

        @Override
        public OutputStream output() {
            return process.getOutputStream();
        }

        @Override
        public boolean isAlive() {
            return process.isAlive();
        }

        @Override
        public List<String> agentCommandOverride() {
            return override;
        }

        @Override
        public boolean stop(boolean force) {
            if (!process.isAlive()) return true;
            if (force) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            } else {
                process.destroy();
            }
            try {
                return process.waitFor(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return !process.isAlive();
            }
        }

        @Override
        public void close() {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            try {
                process.getInputStream().close();
            } catch (IOException ignored) {
            }
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }
            try {
                process.getErrorStream().close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class UnixSocketBridgeConnection implements BridgeConnection {
        private final SocketChannel channel;
        private final InputStream in;
        private final OutputStream out;

        UnixSocketBridgeConnection(SocketChannel channel) {
            this.channel = channel;
            this.in = Channels.newInputStream(channel);
            this.out = Channels.newOutputStream(channel);
        }

        @Override
        public InputStream input() {
            return in;
        }

        @Override
        public OutputStream output() {
            return out;
        }

        @Override
        public boolean isAlive() {
            return channel.isOpen();
        }

        @Override
        public boolean stop(boolean force) {
            close();
            return true;
        }

        @Override
        public void close() {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }

    private final AcpEngineProfile profile;
    private final BridgeTransport transport;
    private final Path workingRoot;
    private final ObjectMapper json;
    private final RunModelProxy modelProxy;
    private final Function<ExecutionSelection.ModelBinding, RunModelProxy.Target> targetResolver;
    private final ExecutionSelection.ModelBinding defaultModel;
    private final EngineToolPolicy toolPolicy;
    private final boolean toolsEnabled;
    private final Duration startupTimeout;

    public AcpContainerEngine(
            AcpEngineProfile profile,
            BridgeTransport transport,
            Path workingRoot,
            ObjectMapper json,
            RunModelProxy modelProxy,
            Function<ExecutionSelection.ModelBinding, RunModelProxy.Target> targetResolver,
            ExecutionSelection.ModelBinding defaultModel,
            EngineToolPolicy toolPolicy,
            boolean toolsEnabled,
            Duration startupTimeout) {
        this.profile = Objects.requireNonNull(profile, "profile");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.workingRoot = Objects.requireNonNull(workingRoot, "workingRoot");
        this.json = Objects.requireNonNull(json, "json");
        this.modelProxy = Objects.requireNonNull(modelProxy, "modelProxy");
        this.targetResolver = Objects.requireNonNull(targetResolver, "targetResolver");
        this.defaultModel = defaultModel;
        this.toolPolicy = Objects.requireNonNull(toolPolicy, "toolPolicy");
        this.toolsEnabled = toolsEnabled;
        this.startupTimeout = startupTimeout == null ? Duration.ofSeconds(10) : startupTimeout;
        long startupMs = this.startupTimeout.toMillis();
        if (startupMs < 50 || startupMs > 60_000)
            throw new IllegalArgumentException("invalid ACP startup timeout");
    }

    public static AcpContainerEngine withModelSettings(
            AcpEngineProfile profile,
            BridgeTransport transport,
            Path workingRoot,
            ObjectMapper json,
            RunModelProxy modelProxy,
            ModelSettings settings,
            boolean localGateway,
            EngineToolPolicy toolPolicy,
            boolean toolsEnabled,
            Duration startupTimeout) {
        var fallback =
                new ExecutionSelection.ModelBinding(
                        "deployment-default",
                        1,
                        "Deployment default",
                        true,
                        "default",
                        settings.getChatModel());
        return new AcpContainerEngine(
                profile,
                transport,
                workingRoot,
                json,
                modelProxy,
                binding -> RunModelProxy.Target.forBinding(settings, binding, localGateway),
                fallback,
                toolPolicy,
                toolsEnabled,
                startupTimeout);
    }

    public AcpEngineProfile profile() {
        return profile;
    }

    @Override
    public AgentRuntime.Descriptor descriptor() {
        return profile.descriptor();
    }

    @Override
    public void validate(JsonNode config) {
        if (config == null || config.isEmpty()) return;
        if (!config.isObject())
            throw new IllegalArgumentException("ACP engine config must be a JSON object");
        // Deployment owns binaries, proxy URLs, and credentials; task config cannot override them.
        var names = config.fieldNames();
        if (names.hasNext())
            throw new IllegalArgumentException(
                    "unsupported ACP engine config key: " + names.next());
    }

    @Override
    public void validateTools(Set<String> names) {
        if (!names.isEmpty() && (!toolsEnabled || !toolPolicy.allowsAllNames(names)))
            throw new ExecutionCapabilities.Unavailable();
    }

    @Override
    public EngineRun start(StartSpec spec, ExecutionContext context) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(context, "context");
        context.checkActive();
        validate(spec.engine().config());
        validateTools(spec.allowedTools());
        if (!spec.engine().id().equals(profile.engineId())
                || !spec.engine().version().equals(profile.version()))
            throw new IllegalArgumentException("ACP engine mismatch: expected " + profile.key());
        if (!spec.allowedTools().isEmpty() && spec.tools() == null)
            throw new IllegalArgumentException("allowed tools require Worker EngineToolCalls");

        var selectedModel = spec.model() != null ? spec.model() : defaultModel;
        if (selectedModel == null)
            throw new IllegalArgumentException("ACP engine requires model binding");
        var target = Objects.requireNonNull(targetResolver.apply(selectedModel), "proxy target");
        if (!target.model.equals(selectedModel.model()))
            throw new IllegalArgumentException("proxy target model mismatch");

        Path runDir = null;
        RunModelProxy.Grant grant = null;
        EngineToolServer toolServer = null;
        BridgeConnection connection = null;
        try {
            Files.createDirectories(workingRoot);
            runDir = Files.createTempDirectory(workingRoot, "acp-run-" + profile.engineId() + "-");
            grant =
                    modelProxy.grant(
                            context,
                            target,
                            spec.tools() == null ? Map.of() : spec.tools().definitions());
            if (!spec.allowedTools().isEmpty()) {
                toolServer = new EngineToolServer(spec.tools(), json);
            }
            connection =
                    transport.open(
                            new LaunchRequest(
                                    profile,
                                    runDir,
                                    selectedModel.model(),
                                    grant,
                                    toolServer,
                                    spec.allowedTools(),
                                    context));
            return new AcpRun(
                    profile,
                    spec,
                    context,
                    selectedModel.model(),
                    runDir,
                    grant,
                    toolServer,
                    connection,
                    json,
                    toolPolicy,
                    startupTimeout);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(connection);
            closeQuietly(toolServer);
            closeQuietly(grant);
            deleteTreeQuietly(runDir);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new EngineEvent.Failure(EngineEvent.Code.STARTUP);
        }
    }

    public static final class AcpRun implements EngineRun {
        private final AcpEngineProfile profile;
        private final StartSpec spec;
        private final ExecutionContext context;
        private final String model;
        private final Path runDir;
        private final RunModelProxy.Grant grant;
        private final EngineToolServer toolServer;
        private final BridgeConnection connection;
        private final ObjectMapper json;
        private final Duration startupTimeout;
        private final AcpBridgeProtocol protocol;
        private final Sinks.Many<EngineEvent> sink =
                Sinks.many()
                        .unicast()
                        .onBackpressureBuffer(new ArrayBlockingQueue<>(EVENT_QUEUE_CAPACITY));
        private final AtomicBoolean subscribed = new AtomicBoolean();
        private final AtomicBoolean cleanedUp = new AtomicBoolean();
        private final AtomicReference<String> rejectedReason = new AtomicReference<>();
        private final AtomicReference<AcpSettlementVerifier.Verdict> lastVerdict =
                new AtomicReference<>();
        private final AtomicReference<Map<String, Object>> lastProxyDiagnostics =
                new AtomicReference<>();
        private final AtomicBoolean lastSideEffectFree = new AtomicBoolean();
        private final Object writeLock = new Object();

        AcpRun(
                AcpEngineProfile profile,
                StartSpec spec,
                ExecutionContext context,
                String model,
                Path runDir,
                RunModelProxy.Grant grant,
                EngineToolServer toolServer,
                BridgeConnection connection,
                ObjectMapper json,
                EngineToolPolicy toolPolicy,
                Duration startupTimeout) {
            this.profile = profile;
            this.spec = spec;
            this.context = context;
            this.model = model;
            this.runDir = runDir;
            this.grant = grant;
            this.toolServer = toolServer;
            this.connection = connection;
            this.json = json;
            this.startupTimeout = startupTimeout;
            this.protocol =
                    new AcpBridgeProtocol(
                            json, spec.allowedTools(), toolPolicy, rejectedReason::set);
        }

        public AcpSettlementVerifier.Verdict lastVerdict() {
            return lastVerdict.get();
        }

        public AcpBridgeProtocol.SettlementReceipt lastReceipt() {
            return protocol.receipt();
        }

        public Map<String, Object> lastProxyDiagnostics() {
            return lastProxyDiagnostics.get();
        }

        public boolean isProvenSideEffectFree() {
            return lastSideEffectFree.get();
        }

        public String rejectedReason() {
            return rejectedReason.get();
        }

        @Override
        public Flux<EngineEvent> events() {
            if (!subscribed.compareAndSet(false, true))
                return Flux.error(new IllegalStateException("EngineRun supports one subscription"));
            return sink.asFlux()
                    .doOnSubscribe(
                            ignored ->
                                    Thread.ofVirtual().name("acp-bridge-reader").start(this::drive))
                    .doOnCancel(this::cancelConnection);
        }

        private void drive() {
            ScheduledExecutorService startupWatchdog =
                    Executors.newSingleThreadScheduledExecutor(
                            r -> Thread.ofVirtual().name("acp-startup-watchdog").unstarted(r));
            var watchdogTask =
                    startupWatchdog.schedule(
                            () -> {
                                if (!protocol.readySeen() && !protocol.settledSeen()) {
                                    rejectedReason.compareAndSet(null, "acp_startup_timeout");
                                    emitFailed(EngineEvent.Code.STARTUP);
                                    closeQuietly(connection);
                                }
                            },
                            startupTimeout.toMillis(),
                            TimeUnit.MILLISECONDS);
            try {
                sendStart();
                var in = connection.input();
                while (true) {
                    byte[] line = readBoundedLine(in, AcpBridgeProtocol.MAX_FRAME_BYTES);
                    if (line == null) break;
                    if (line.length == 0) continue;
                    var events = protocol.acceptLine(line);
                    for (var event : events) {
                        if (event instanceof EngineEvent.Ready) watchdogTask.cancel(false);
                        if (!emitNext(event)) return;
                    }
                    if (protocol.settledSeen()) {
                        watchdogTask.cancel(false);
                        settle();
                        return;
                    }
                }
                watchdogTask.cancel(false);
                if (!protocol.settledSeen()) {
                    var code =
                            protocol.readySeen()
                                    ? connection.exitFailure()
                                    : EngineEvent.Code.STARTUP;
                    rejectedReason.compareAndSet(null, "bridge_eof_before_settled");
                    emitFailed(code);
                }
            } catch (EngineEvent.Failure failure) {
                watchdogTask.cancel(false);
                emitFailed(failure.code());
            } catch (IOException io) {
                watchdogTask.cancel(false);
                if (!protocol.settledSeen()) {
                    var code =
                            protocol.readySeen()
                                    ? connection.exitFailure()
                                    : EngineEvent.Code.STARTUP;
                    rejectedReason.compareAndSet(null, "bridge_io_error");
                    emitFailed(code);
                }
            } finally {
                watchdogTask.cancel(false);
                startupWatchdog.shutdownNow();
            }
        }

        private void sendStart() throws IOException {
            var system = new StringBuilder();
            var userPrompt = new StringBuilder();
            int nonSystemCount = 0;
            String singleUserContent = null;
            for (var message : spec.inputs()) {
                if ("system".equals(message.role())) {
                    if (!system.isEmpty()) system.append("\n\n");
                    system.append(message.content());
                } else {
                    nonSystemCount++;
                    singleUserContent = message.content();
                    if (!userPrompt.isEmpty()) userPrompt.append("\n\n");
                    userPrompt.append(message.role()).append(":\n").append(message.content());
                }
            }
            String prompt = nonSystemCount == 1 ? singleUserContent : userPrompt.toString();
            String systemPrompt = system.isEmpty() ? null : system.toString();
            String requestId = context.runId() + "-" + context.epoch() + "-" + UUID.randomUUID();
            long remainingMs =
                    Math.max(1000L, TimeUnit.NANOSECONDS.toMillis(context.remainingNanos()));
            var env = connection.modelEnvironment(profile.buildContainerEnv(grant, model));
            var cmd =
                    protocol.startCommand(
                            requestId,
                            profile.acpxAgent(),
                            connection.workingDirectory() == null
                                    ? runDir.toAbsolutePath().toString()
                                    : connection.workingDirectory(),
                            prompt,
                            systemPrompt,
                            model,
                            connection.toolManifest(
                                    toolServer == null ? null : toolServer.manifest()),
                            env,
                            connection.agentCommandOverride(),
                            remainingMs);
            sendJson(cmd);
        }

        private void settle() {
            var proxySnapshot = grant.diagnostics();
            boolean inFlight = grant.inFlight();
            lastProxyDiagnostics.set(proxySnapshot);
            var ledger =
                    AcpSettlementVerifier.ToolLedgerView.from(spec.tools(), spec.allowedTools());
            var receipt = protocol.receipt();
            lastSideEffectFree.set(
                    AcpSettlementVerifier.isProvenSideEffectFree(
                            receipt == null ? null : receipt.assurance(),
                            proxySnapshot,
                            ledger.callCount()));
            var evidence =
                    new AcpSettlementVerifier.Evidence(
                            receipt,
                            protocol.observationSummary(),
                            proxySnapshot,
                            inFlight,
                            ledger);
            var verdict = AcpSettlementVerifier.verify(evidence);
            if (!connection.authorizeSettlement(evidence)) {
                rejectedReason.compareAndSet(null, "durable_pool_settlement_fenced");
                emitFailed(EngineEvent.Code.STOP_FAILED);
                return;
            }
            lastVerdict.set(verdict);
            if (verdict instanceof AcpSettlementVerifier.Verdict.Accepted accepted) {
                if (!emitNext(new EngineEvent.AssistantCompleted(accepted.assistantText()))) return;
                if (!emitNext(new EngineEvent.Settled(false))) return;
                sink.tryEmitComplete();
            } else if (verdict instanceof AcpSettlementVerifier.Verdict.Aborted) {
                emitNext(new EngineEvent.Settled(true));
                sink.tryEmitComplete();
            } else if (verdict instanceof AcpSettlementVerifier.Verdict.RejectedModel modelFail) {
                rejectedReason.compareAndSet(null, modelFail.reason());
                sink.tryEmitError(new ModelFailure(modelFail.kind()));
            } else if (verdict instanceof AcpSettlementVerifier.Verdict.RejectedEngine engineFail) {
                rejectedReason.compareAndSet(null, engineFail.reason());
                emitFailed(engineFail.code());
            }
        }

        private void sendJson(Map<String, Object> payload) throws IOException {
            byte[] bytes =
                    (json.writeValueAsString(payload) + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > AcpBridgeProtocol.MAX_FRAME_BYTES)
                throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
            synchronized (writeLock) {
                var out = connection.output();
                out.write(bytes);
                out.flush();
            }
        }

        private boolean emitNext(EngineEvent event) {
            var result = sink.tryEmitNext(event);
            if (result.isSuccess()) return true;
            if (result == Sinks.EmitResult.FAIL_OVERFLOW) {
                rejectedReason.compareAndSet(null, "event_sink_overflow");
                sink.tryEmitError(new EngineEvent.Failure(EngineEvent.Code.BACKPRESSURE));
            }
            return false;
        }

        private void emitFailed(EngineEvent.Code code) {
            sink.tryEmitNext(new EngineEvent.Failed(code));
            sink.tryEmitComplete();
        }

        private void cancelConnection() {
            try {
                sendJson(protocol.cancelCommand("subscriber_cancelled"));
            } catch (IOException | RuntimeException ignored) {
            }
        }

        @Override
        public void captureDiagnostics(String outcome, String branch) {
            var snapshot = grant.diagnostics();
            lastProxyDiagnostics.compareAndSet(null, snapshot);
            if (!"SUCCESS".equals(outcome)) {
                var receipt = protocol.receipt();
                String errorCode =
                        receipt != null && receipt.turnResult() != null
                                ? receipt.turnResult().errorCode()
                                : null;
                LOG.warn(
                        "acp_engine_run_diagnostics engine={} partition={} outcome={} branch={}"
                                + " rejected={} errorCode={} proxyTerminal={} proxyRequests={}"
                                + " proxyFailed={}",
                        profile.key(),
                        profile.poolPartition(),
                        outcome,
                        branch,
                        rejectedReason.get(),
                        errorCode,
                        snapshot.get("terminal"),
                        snapshot.get("requestOrdinal"),
                        snapshot.get("failedRequests"));
            }
        }

        @Override
        public Mono<Boolean> stop(CancelReason reason, CancelStage stage) {
            return Mono.fromCallable(
                            () -> {
                                switch (stage) {
                                    case ABORT -> {
                                        try {
                                            sendJson(protocol.cancelCommand(reason.name()));
                                        } catch (IOException | RuntimeException ignored) {
                                        }
                                        return !connection.isAlive();
                                    }
                                    case CLOSE_INPUT -> {
                                        try {
                                            sendJson(protocol.shutdownCommand());
                                            synchronized (writeLock) {
                                                connection.output().close();
                                            }
                                        } catch (IOException | RuntimeException ignored) {
                                        }
                                        boolean stopped = connection.stop(false);
                                        if (stopped) cleanupResources();
                                        return stopped;
                                    }
                                    case TERMINATE -> {
                                        boolean stopped = connection.stop(false);
                                        if (stopped) cleanupResources();
                                        return stopped;
                                    }
                                    case KILL -> {
                                        boolean stopped = connection.stop(true);
                                        cleanupResources();
                                        return stopped || !connection.isAlive();
                                    }
                                }
                                return false;
                            })
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }

        private void cleanupResources() {
            if (!cleanedUp.compareAndSet(false, true)) return;
            closeQuietly(connection);
            closeQuietly(toolServer);
            closeQuietly(grant);
            deleteTreeQuietly(runDir);
        }
    }

    static byte[] readBoundedLine(InputStream in, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream(256);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (out.size() >= maxBytes) throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
            out.write(b);
        }
        if (!any) return null;
        byte[] bytes = out.toByteArray();
        if (bytes.length > 0 && bytes[bytes.length - 1] == '\r') {
            return java.util.Arrays.copyOf(bytes, bytes.length - 1);
        }
        return bytes;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    private static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder())
                    .forEach(
                            path -> {
                                try {
                                    Files.deleteIfExists(path);
                                } catch (IOException ignored) {
                                }
                            });
        } catch (IOException ignored) {
        }
    }
}
