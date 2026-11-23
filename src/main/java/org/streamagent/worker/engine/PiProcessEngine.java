package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.execution.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deployment-owned executable only. Not auto-registered; no tenant traffic before proxy isolation.
 */
public final class PiProcessEngine implements ExecutionEngine {
    private static final org.slf4j.Logger ACP_LOG =
            org.slf4j.LoggerFactory.getLogger(PiProcessEngine.class);
    private final List<String> command;
    private final Path workingRoot;
    private final Map<String, String> environment;
    private final ObjectMapper json;
    private final int maxRecordBytes;
    private final Map<String, String> providers;
    private final long startupTimeoutMs;
    private final ProxyAccess proxyAccess;
    private final boolean resourceBridge;
    private final boolean acpProtocol;
    private final EngineToolPolicy toolPolicy;

    /** Operator-owned transport selection, never a task-supplied engine option. */
    public PiProcessEngine withAcpProtocol() {
        return new PiProcessEngine(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                proxyAccess,
                resourceBridge,
                true,
                toolPolicy);
    }

    public String protocolName() {
        return acpProtocol ? "acp-v1" : "pi-rpc";
    }

    public PiProcessEngine withResourceTools() {
        return withToolPolicy(EngineToolPolicy.resourceOnly());
    }

    public PiProcessEngine withToolPolicy(EngineToolPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        if (proxyAccess == null)
            throw new IllegalArgumentException("resource tools require model proxy");
        return new PiProcessEngine(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                proxyAccess,
                true,
                acpProtocol,
                policy);
    }

    @Override
    public void validateTools(Set<String> names) {
        if (!names.isEmpty() && (!resourceBridge || !toolPolicy.allowsAllNames(names)))
            throw new ExecutionCapabilities.Unavailable();
    }

    private record ProxyAccess(
            RunModelProxy proxy,
            java.util.function.Function<
                            org.streamagent.domain.model.ExecutionSelection.ModelBinding,
                            RunModelProxy.Target>
                    targets,
            org.streamagent.domain.model.ExecutionSelection.ModelBinding defaultModel,
            PiProcessTransport transport) {}

    public PiProcessEngine withModelProxy(
            RunModelProxy proxy,
            java.util.function.Function<
                            org.streamagent.domain.model.ExecutionSelection.ModelBinding,
                            RunModelProxy.Target>
                    targets) {
        return new PiProcessEngine(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                new ProxyAccess(
                        java.util.Objects.requireNonNull(proxy),
                        java.util.Objects.requireNonNull(targets),
                        null,
                        proxyAccess == null ? null : proxyAccess.transport()),
                resourceBridge,
                acpProtocol,
                toolPolicy);
    }

    /** An omitted Agent binding inherits the platform default, never Pi's ambient provider. */
    public PiProcessEngine withModelProxy(
            RunModelProxy proxy, org.streamagent.domain.model.ModelSettings settings) {
        return withModelProxy(proxy, settings, false);
    }

    /** Deployment-only bridge, never a task/engine configuration option. */
    public PiProcessEngine withModelProxy(
            RunModelProxy proxy,
            org.streamagent.domain.model.ModelSettings settings,
            boolean localGateway) {
        var fallback =
                new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                        "deployment-default",
                        1,
                        "Deployment default",
                        true,
                        "default",
                        settings.getChatModel());
        return new PiProcessEngine(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                new ProxyAccess(
                        java.util.Objects.requireNonNull(proxy),
                        binding -> RunModelProxy.Target.forBinding(settings, binding, localGateway),
                        fallback,
                        proxyAccess == null ? null : proxyAccess.transport()),
                resourceBridge,
                acpProtocol,
                toolPolicy);
    }

    public PiProcessEngine withProcessTransport(PiProcessTransport transport) {
        if (proxyAccess == null)
            throw new IllegalArgumentException("container transport requires model proxy");
        return new PiProcessEngine(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                new ProxyAccess(
                        proxyAccess.proxy(),
                        proxyAccess.targets(),
                        proxyAccess.defaultModel(),
                        Objects.requireNonNull(transport)),
                resourceBridge,
                acpProtocol,
                toolPolicy);
    }

    public PiProcessEngine withStartupTimeout(java.time.Duration timeout) {
        long millis = timeout.toMillis();
        if (millis < 50 || millis > 60000)
            throw new IllegalArgumentException("invalid Pi startup timeout");
        return new PiProcessEngine(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                millis,
                proxyAccess,
                resourceBridge,
                acpProtocol,
                toolPolicy);
    }

    public PiProcessEngine(
            List<String> command,
            Path workingRoot,
            Map<String, String> environment,
            ObjectMapper json,
            int maxRecordBytes) {
        this(command, workingRoot, environment, json, maxRecordBytes, Map.of());
    }

    public PiProcessEngine(
            List<String> command,
            Path workingRoot,
            Map<String, String> environment,
            ObjectMapper json,
            int maxRecordBytes,
            Map<String, String> providers) {
        this(command, workingRoot, environment, json, maxRecordBytes, providers, 5000);
    }

    private PiProcessEngine(
            List<String> command,
            Path workingRoot,
            Map<String, String> environment,
            ObjectMapper json,
            int maxRecordBytes,
            Map<String, String> providers,
            long startupTimeoutMs) {
        this(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                null);
    }

    private PiProcessEngine(
            List<String> command,
            Path workingRoot,
            Map<String, String> environment,
            ObjectMapper json,
            int maxRecordBytes,
            Map<String, String> providers,
            long startupTimeoutMs,
            ProxyAccess proxyAccess) {
        this(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                proxyAccess,
                false);
    }

    private PiProcessEngine(
            List<String> command,
            Path workingRoot,
            Map<String, String> environment,
            ObjectMapper json,
            int maxRecordBytes,
            Map<String, String> providers,
            long startupTimeoutMs,
            ProxyAccess proxyAccess,
            boolean resourceBridge) {
        this(
                command,
                workingRoot,
                environment,
                json,
                maxRecordBytes,
                providers,
                startupTimeoutMs,
                proxyAccess,
                resourceBridge,
                Boolean.getBoolean("streamagent.pi.acp"),
                EngineToolPolicy.resourceOnly());
    }

    private PiProcessEngine(
            List<String> command,
            Path workingRoot,
            Map<String, String> environment,
            ObjectMapper json,
            int maxRecordBytes,
            Map<String, String> providers,
            long startupTimeoutMs,
            ProxyAccess proxyAccess,
            boolean resourceBridge,
            boolean acpProtocol,
            EngineToolPolicy toolPolicy) {
        this.acpProtocol = acpProtocol;
        this.resourceBridge = resourceBridge;
        this.toolPolicy = Objects.requireNonNull(toolPolicy, "toolPolicy");
        if (command.isEmpty()
                || !Path.of(command.getFirst()).isAbsolute()
                || maxRecordBytes < 1024
                || maxRecordBytes > 4 * 1024 * 1024)
            throw new IllegalArgumentException("invalid Pi deployment configuration");
        this.command = List.copyOf(command);
        this.workingRoot = workingRoot.toAbsolutePath();
        this.environment = Map.copyOf(environment);
        this.json = json;
        this.maxRecordBytes = maxRecordBytes;
        this.providers = Map.copyOf(providers);
        this.startupTimeoutMs = startupTimeoutMs;
        this.proxyAccess = proxyAccess;
        if (proxyAccess != null && command.size() > 2)
            throw new IllegalArgumentException("proxy executable must not embed CLI arguments");
        if (this.providers.values().stream().anyMatch(p -> !p.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("invalid Pi provider mapping");
    }

    @Override
    public boolean supportsModelOnlyReplay() {
        return proxyAccess != null && proxyAccess.transport() instanceof PiContainerRuntime;
    }

    public AgentRuntime.Descriptor descriptor() {
        return new AgentRuntime.Descriptor(
                "pi",
                "1.5.2",
                !resourceBridge
                        ? Set.of("streaming", "cancellation", "structured_result")
                        : Set.of("streaming", "cancellation", "structured_result", "tool_calling"));
    }

    public void validate(JsonNode config) {
        if (config == null || !config.isObject() || !config.isEmpty())
            throw new IllegalArgumentException(
                    "Pi POC accepts no application process configuration");
    }

    public EngineRun start(StartSpec spec, ExecutionContext context) {
        validate(spec.engine().config());
        validateTools(spec.allowedTools());
        var selectedModel =
                spec.model() != null
                        ? spec.model()
                        : proxyAccess == null ? null : proxyAccess.defaultModel();
        if (!spec.allowedTools().isEmpty() && spec.tools() == null
                || !spec.engine().key().equals("pi@1.5.2")
                || proxyAccess != null && selectedModel == null
                || selectedModel != null
                        && (!selectedModel.enabled()
                                || proxyAccess == null
                                        && !providers.containsKey(selectedModel.route())))
            throw new ExecutionCapabilities.Unavailable();
        context.checkActive();
        Path directory = null;
        RunModelProxy.Grant grant = null;
        EngineToolServer bridge = null;
        PiProcessTransport.Handle physical = null;
        var diagnostics = new PiProtocolDiagnostics(context, maxRecordBytes, spec.allowedTools());
        try {
            diagnostics.phase("prepare");
            diagnostics.branch("startup_prepare");
            Files.createDirectories(workingRoot);
            directory = Files.createTempDirectory(workingRoot, "pi-run-");
            var args = new ArrayList<>(command);
            var system = new StringBuilder();
            for (var message : spec.inputs())
                if (message.role().equals("system"))
                    system.append(message.content()).append("\n\n");
            if (!system.isEmpty()) {
                Path prompt = directory.resolve("system-prompt.txt");
                Files.writeString(prompt, system, StandardCharsets.UTF_8);
                args.addAll(List.of("--system-prompt", prompt.toString()));
            }
            if (proxyAccess != null) {
                var target =
                        java.util.Objects.requireNonNull(
                                proxyAccess.targets().apply(selectedModel));
                if (!target.model.equals(selectedModel.model())
                        || !target.route.equals(selectedModel.route()))
                    throw new ExecutionCapabilities.Unavailable();
                grant =
                        proxyAccess
                                .proxy()
                                .grant(
                                        context,
                                        target,
                                        spec.tools() == null
                                                ? Map.of()
                                                : spec.tools().definitions());
                var provider = json.createObjectNode();
                provider.put("baseUrl", grant.baseUrl())
                        .put("api", "openai-completions")
                        .put("apiKey", grant.token());
                provider.putArray("models").addObject().put("id", selectedModel.model());
                var catalog = json.createObjectNode();
                catalog.putObject("providers").set("stream-agent", provider);
                Path agent = Files.createDirectory(directory.resolve("agent"));
                Files.writeString(
                        agent.resolve("models.json"),
                        json.writeValueAsString(catalog),
                        StandardCharsets.UTF_8);
                args.addAll(
                        List.of("--provider", "stream-agent", "--model", selectedModel.model()));
            } else if (selectedModel != null)
                args.addAll(
                        List.of(
                                "--provider",
                                providers.get(selectedModel.route()),
                                "--model",
                                selectedModel.model()));
            args.addAll(
                    List.of(
                            "--mode",
                            "rpc",
                            "--no-session",
                            "--no-tools",
                            "--no-extensions",
                            "--no-skills",
                            "--no-prompt-templates",
                            "--no-context-files",
                            "--no-themes"));
            if (!spec.allowedTools().isEmpty()) {
                bridge = new EngineToolServer(spec.tools(), json);
                Files.writeString(
                        directory.resolve("agent/mcp.json"),
                        json.writeValueAsString(bridge.configuration()),
                        StandardCharsets.UTF_8);
                args.addAll(
                        List.of(
                                "-e",
                                "builtin:mcp",
                                "--tools",
                                spec.allowedTools().stream()
                                        .sorted()
                                        .map(name -> "mcp__streamagent__" + name)
                                        .collect(java.util.stream.Collectors.joining(","))));
            } else args.add("--no-mcp");
            var builder = new ProcessBuilder(args).directory(directory.toFile());
            builder.environment().clear();
            if (proxyAccess == null) builder.environment().putAll(environment);
            else
                environment.forEach(
                        (key, value) -> {
                            if (Set.of("PATH", "LANG", "LC_ALL", "TZ", "TMPDIR", "TMP", "TEMP")
                                    .contains(key)) builder.environment().put(key, value);
                        });
            builder.environment().put("PI_OFFLINE", "1");
            builder.environment().put("HOME", directory.toString());
            builder.environment().put("PI_CODING_AGENT_DIR", directory.resolve("agent").toString());
            context.checkActive();
            diagnostics.phase("transport_start");
            diagnostics.branch("transport_start");
            physical =
                    proxyAccess == null || proxyAccess.transport() == null
                            ? null
                            : Objects.requireNonNull(
                                    proxyAccess
                                            .transport()
                                            .start(
                                                    builder,
                                                    directory,
                                                    selectedModel.model(),
                                                    grant,
                                                    bridge,
                                                    spec.allowedTools(),
                                                    context),
                                    "engine transport returned no handle");
            return new Run(
                    physical == null ? builder.start() : physical.process(),
                    directory,
                    spec,
                    context,
                    grant,
                    bridge,
                    physical,
                    diagnostics);
        } catch (IOException | RuntimeException failure) {
            diagnostics.failure(failure);
            diagnostics.proxy(grant);
            diagnostics.persist(
                    PiDiagnosticPersistence.root(workingRoot),
                    physical == null ? null : physical.process(),
                    physical == null ? "unavailable" : physical.executionId(),
                    failure instanceof java.util.concurrent.CancellationException
                            ? "CANCELLED"
                            : "STARTUP",
                    "startup");
            if (grant != null) grant.close();
            if (physical != null) physical.close();
            if (bridge != null) bridge.close();
            cleanKnown(directory);
            if (failure instanceof RuntimeException runtime) throw runtime;
            var startup = new EngineEvent.Failure(EngineEvent.Code.STARTUP);
            startup.initCause(failure);
            throw startup;
        }
    }

    private static void cleanKnown(Path directory) {
        if (directory == null) return;
        try {
            Files.deleteIfExists(directory.resolve("system-prompt.txt"));
            Files.deleteIfExists(directory.resolve("tools.json"));
            // Never traverse an engine-replaced directory symlink during credential cleanup.
            if (!Files.isSymbolicLink(directory.resolve("agent"))) {
                Files.deleteIfExists(directory.resolve("agent/models.json"));
                Files.deleteIfExists(directory.resolve("agent/mcp.json"));
            }
            Files.deleteIfExists(directory.resolve("agent"));
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
        }
    }

    private final class Run implements EngineRun {
        final Process process;
        final Path directory;
        final AtomicBoolean subscribed = new AtomicBoolean();
        final AtomicBoolean disposed = new AtomicBoolean();
        final Map<Long, ProcessHandle> descendants = new java.util.concurrent.ConcurrentHashMap<>();
        final OutputStream input;
        final StartSpec spec;
        final ExecutionContext context;
        final RunModelProxy.Grant grant;
        final EngineToolServer bridge;
        final PiProcessTransport.Handle physical;
        final PiProtocolDiagnostics diagnostics;
        final PiAcpProtocol acp;

        Run(
                Process process,
                Path directory,
                StartSpec spec,
                ExecutionContext context,
                RunModelProxy.Grant grant,
                EngineToolServer bridge,
                PiProcessTransport.Handle physical,
                PiProtocolDiagnostics diagnostics) {
            this.physical = physical;
            this.bridge = bridge;
            this.grant = grant;
            this.process = process;
            this.directory = directory;
            this.spec = spec;
            this.context = context;
            this.diagnostics = diagnostics;
            this.acp =
                    acpProtocol
                            ? new PiAcpProtocol(
                                    spec.allowedTools(),
                                    diagnostics::branch,
                                    diagnostics::record,
                                    toolPolicy,
                                    diagnostics::toolRejection)
                            : null;
            if (physical != null)
                physical.beforeClose(
                        () -> captureDiagnostics("external_cleanup", "external_cleanup"));
            input = process.getOutputStream();
            Thread.ofVirtual()
                    .name("pi-stderr-drain")
                    .start(
                            () -> {
                                try (var stream = process.getErrorStream()) {
                                    byte[] buffer = new byte[4096];
                                    int read;
                                    while ((read = stream.read(buffer)) != -1)
                                        diagnostics.stderr(read);
                                } catch (IOException ignored) {
                                }
                            });
        }

        public Flux<EngineEvent> events() {
            return Flux.<EngineEvent>create(
                            sink -> {
                                if (!subscribed.compareAndSet(false, true)) {
                                    diagnostics.branch("duplicate_subscription");
                                    diagnostics.report(EngineEvent.Code.PROTOCOL, process);
                                    sink.error(new EngineEvent.Failure(EngineEvent.Code.PROTOCOL));
                                    return;
                                }
                                var reader =
                                        Thread.ofVirtual()
                                                .name("pi-rpc-reader")
                                                .start(
                                                        () -> {
                                                            var protocol =
                                                                    new PiRpcProtocol(
                                                                            spec.allowedTools(),
                                                                            diagnostics::branch,
                                                                            toolPolicy,
                                                                            diagnostics::toolRejection);
                                                            boolean prompted = false;
                                                            try (var output =
                                                                    process.getInputStream()) {
                                                                diagnostics.phase("send_state");
                                                                diagnostics.branch("state_write");
                                                                if (acp != null)
                                                                    send(acp.initialize());
                                                                else
                                                                    send(
                                                                            Map.of(
                                                                                    "id",
                                                                                    "state",
                                                                                    "type",
                                                                                    "get_state"));
                                                                diagnostics.phase("wait_state");
                                                                while (!sink.isCancelled()) {
                                                                    diagnostics.branch(
                                                                            "frame_read");
                                                                    var record =
                                                                            readRecord(
                                                                                    output,
                                                                                    diagnostics);
                                                                    if (record == null) {
                                                                        if (sink.isCancelled())
                                                                            return;
                                                                        diagnostics.branch(
                                                                                "stdout_eof");
                                                                        throw new EngineEvent
                                                                                .Failure(
                                                                                physical == null
                                                                                        ? EngineEvent
                                                                                                .Code
                                                                                                .EXITED
                                                                                        : physical
                                                                                                .exitFailure());
                                                                    }
                                                                    if (acp == null)
                                                                        diagnostics.record(record);
                                                                    context.checkActive();
                                                                    if (acp == null
                                                                            && record.path("type")
                                                                                    .asText()
                                                                                    .equals(
                                                                                            "response")
                                                                            && record.path("id")
                                                                                    .asText()
                                                                                    .equals(
                                                                                            "state")) {
                                                                        diagnostics.branch(
                                                                                "state_response");
                                                                        if (prompted
                                                                                || !record.path(
                                                                                                "command")
                                                                                        .asText()
                                                                                        .equals(
                                                                                                "get_state")
                                                                                || !record.path(
                                                                                                "success")
                                                                                        .asBoolean())
                                                                            throw new EngineEvent
                                                                                    .Failure(
                                                                                    EngineEvent.Code
                                                                                            .PROTOCOL);
                                                                        prompted = true;
                                                                        emit(
                                                                                sink,
                                                                                new EngineEvent
                                                                                        .Ready());
                                                                        var prompt =
                                                                                new StringBuilder();
                                                                        for (var message :
                                                                                spec.inputs())
                                                                            if (!message.role()
                                                                                    .equals(
                                                                                            "system"))
                                                                                prompt.append(
                                                                                                message
                                                                                                        .role())
                                                                                        .append(
                                                                                                ":\n")
                                                                                        .append(
                                                                                                message
                                                                                                        .content())
                                                                                        .append(
                                                                                                "\n\n");
                                                                        diagnostics.phase(
                                                                                "send_prompt");
                                                                        diagnostics.branch(
                                                                                "prompt_write");
                                                                        send(
                                                                                Map.of(
                                                                                        "id",
                                                                                        "prompt",
                                                                                        "type",
                                                                                        "prompt",
                                                                                        "message",
                                                                                        prompt
                                                                                                .toString()));
                                                                        diagnostics.phase("stream");
                                                                    }
                                                                    diagnostics.branch(
                                                                            "rpc_event_validation");
                                                                    for (var event :
                                                                            (acp == null
                                                                                    ? protocol
                                                                                            .accept(
                                                                                                    record)
                                                                                    : acp.accept(
                                                                                            record,
                                                                                            this
                                                                                                    ::sendAcp))) {
                                                                        if (acp != null
                                                                                && event
                                                                                        instanceof
                                                                                        EngineEvent
                                                                                                .Ready) {
                                                                            try {
                                                                                ACP_LOG.info(
                                                                                        "pi_acp_session"
                                                                                            + " run={}"
                                                                                            + " epoch={}"
                                                                                            + " execution={}"
                                                                                            + " acp_session={}",
                                                                                        context
                                                                                                .runId(),
                                                                                        context
                                                                                                .epoch(),
                                                                                        physical
                                                                                                        == null
                                                                                                ? "unavailable"
                                                                                                : physical
                                                                                                        .executionId(),
                                                                                        acp
                                                                                                .sessionId());
                                                                            } catch (
                                                                                    RuntimeException
                                                                                            ignored) {
                                                                            }
                                                                            diagnostics.phase(
                                                                                    "send_prompt");
                                                                            var text =
                                                                                    new StringBuilder();
                                                                            for (var message :
                                                                                    spec.inputs())
                                                                                if (!message.role()
                                                                                        .equals(
                                                                                                "system"))
                                                                                    text.append(
                                                                                                    message
                                                                                                            .role())
                                                                                            .append(
                                                                                                    ":\n")
                                                                                            .append(
                                                                                                    message
                                                                                                            .content())
                                                                                            .append(
                                                                                                    "\n\n");
                                                                            send(
                                                                                    acp.prompt(
                                                                                            text
                                                                                                    .toString()));
                                                                            diagnostics.phase(
                                                                                    "stream");
                                                                        }
                                                                        if (grant != null
                                                                                && grant.metered()
                                                                                && (event
                                                                                                instanceof
                                                                                                EngineEvent
                                                                                                        .ModelStarted
                                                                                        || event
                                                                                                instanceof
                                                                                                EngineEvent
                                                                                                        .ModelCompleted))
                                                                            continue;
                                                                        emit(sink, event);
                                                                        if (event
                                                                                instanceof
                                                                                EngineEvent
                                                                                        .Settled) {
                                                                            sink.complete();
                                                                            return;
                                                                        }
                                                                    }
                                                                }
                                                            } catch (Throwable failure) {
                                                                if (sink.isCancelled()) return;
                                                                diagnostics.failure(failure);
                                                                if (physical != null
                                                                        && (failure
                                                                                        instanceof
                                                                                        IOException
                                                                                || failure
                                                                                                instanceof
                                                                                                EngineEvent
                                                                                                                .Failure
                                                                                                        engine
                                                                                        && engine
                                                                                                        .code()
                                                                                                == EngineEvent
                                                                                                        .Code
                                                                                                        .PROTOCOL)) {
                                                                    if (physical.exitFailure()
                                                                            == EngineEvent.Code.OOM)
                                                                        failure =
                                                                                new EngineEvent
                                                                                        .Failure(
                                                                                        EngineEvent
                                                                                                .Code
                                                                                                .OOM);
                                                                }
                                                                var mapped =
                                                                        failure
                                                                                                instanceof
                                                                                                EngineEvent
                                                                                                        .Failure
                                                                                        || failure
                                                                                                instanceof
                                                                                                java
                                                                                                        .util
                                                                                                        .concurrent
                                                                                                        .CancellationException
                                                                                ? failure
                                                                                : new EngineEvent
                                                                                        .Failure(
                                                                                        EngineEvent
                                                                                                .Code
                                                                                                .PROTOCOL);
                                                                if (mapped
                                                                        instanceof
                                                                        EngineEvent.Failure
                                                                                engineFailure)
                                                                    diagnostics.report(
                                                                            engineFailure.code(),
                                                                            process);
                                                                sink.error(mapped);
                                                            }
                                                        });
                                sink.onDispose(
                                        () -> {
                                            reader.interrupt();
                                        });
                            },
                            reactor.core.publisher.FluxSink.OverflowStrategy.ERROR)
                    .timeout(
                            Mono.delay(java.time.Duration.ofMillis(startupTimeoutMs)),
                            ignored -> Mono.never())
                    .onErrorMap(
                            java.util.concurrent.TimeoutException.class,
                            ignored -> {
                                diagnostics.branch("startup_timeout");
                                diagnostics.report(EngineEvent.Code.STARTUP, process);
                                return new EngineEvent.Failure(EngineEvent.Code.STARTUP);
                            });
        }

        /** Pause the pipe reader instead of overflowing on a valid burst of output deltas. */
        private void emit(reactor.core.publisher.FluxSink<EngineEvent> sink, EngineEvent event)
                throws InterruptedException {
            while (!sink.isCancelled() && sink.requestedFromDownstream() == 0) {
                context.checkActive();
                Thread.sleep(2);
            }
            if (sink.isCancelled())
                throw new java.util.concurrent.CancellationException("engine stream closed");
            context.checkActive();
            sink.next(event);
        }

        synchronized void send(Map<String, Object> value) throws IOException {
            input.write(json.writeValueAsBytes(value));
            input.write('\n');
            input.flush();
        }

        private void sendAcp(Map<String, Object> value) {
            try {
                send(value);
            } catch (IOException failure) {
                throw new EngineEvent.Failure(EngineEvent.Code.EXITED);
            }
        }

        public Mono<Boolean> stop(CancelReason reason, CancelStage stage) {
            if (grant != null) grant.close();
            if (bridge != null) bridge.close();
            return Mono.fromCallable(
                            () -> {
                                captureDiagnostics(reason.name(), "stop");
                                if (physical != null) {
                                    if (acp != null
                                            && stage == CancelStage.ABORT
                                            && process.isAlive()) {
                                        try {
                                            send(acp.cancel());
                                        } catch (IOException ignored) {
                                        }
                                    }
                                    boolean stopped = physical.stop();
                                    if (stopped) cleanup();
                                    return stopped;
                                }
                                process.descendants()
                                        .forEach(child -> descendants.put(child.pid(), child));
                                if (!process.isAlive()
                                        && descendants.values().stream()
                                                .noneMatch(ProcessHandle::isAlive)) {
                                    cleanup();
                                    return true;
                                }
                                switch (stage) {
                                    case ABORT -> {
                                        if (process.isAlive())
                                            send(
                                                    acp == null
                                                            ? Map.of("id", "abort", "type", "abort")
                                                            : acp.cancel());
                                    }
                                    case CLOSE_INPUT -> input.close();
                                    case TERMINATE -> {
                                        descendants.values().forEach(ProcessHandle::destroy);
                                        process.destroy();
                                    }
                                    case KILL -> {
                                        descendants
                                                .values()
                                                .forEach(ProcessHandle::destroyForcibly);
                                        process.destroyForcibly();
                                    }
                                }
                                boolean exited =
                                        process.waitFor(
                                                100, java.util.concurrent.TimeUnit.MILLISECONDS);
                                long settleUntil =
                                        System.nanoTime()
                                                + java.util.concurrent.TimeUnit.MILLISECONDS
                                                        .toNanos(100);
                                while (exited
                                        && descendants.values().stream()
                                                .anyMatch(ProcessHandle::isAlive)
                                        && System.nanoTime() < settleUntil) Thread.sleep(5);
                                boolean stopped =
                                        exited
                                                && descendants.values().stream()
                                                        .noneMatch(ProcessHandle::isAlive);
                                if (stopped) cleanup();
                                return stopped;
                            })
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }

        @Override
        public void captureDiagnostics(String outcome, String branch) {
            diagnostics.proxy(grant);
            diagnostics.persist(
                    PiDiagnosticPersistence.root(workingRoot),
                    process,
                    physical == null ? "unavailable" : physical.executionId(),
                    outcome,
                    branch);
        }

        void cleanup() {
            if (!disposed.compareAndSet(false, true)) return;
            if (grant != null) grant.close();
            if (bridge != null) bridge.close();
            try {
                input.close();
                process.getInputStream().close();
                process.getErrorStream().close();
            } catch (IOException ignored) {
            }
            if (physical != null) physical.close();
            cleanKnown(directory);
        }
    }

    private JsonNode readRecord(InputStream stream, PiProtocolDiagnostics diagnostics)
            throws IOException {
        var bytes = new ByteArrayOutputStream();
        int value;
        while ((value = stream.read()) != -1) {
            if (value == '\n') break;
            if (bytes.size() >= maxRecordBytes) {
                diagnostics.frame(bytes.size());
                diagnostics.branch("frame_limit");
                throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
            }
            bytes.write(value);
        }
        diagnostics.frame(bytes.size());
        if (value == -1) {
            if (bytes.size() != 0) {
                diagnostics.branch("frame_truncated");
                throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
            }
            return null;
        }
        byte[] body = bytes.toByteArray();
        int length = body.length;
        if (length > 0 && body[length - 1] == '\r') length--;
        // Decoder rejects malformed UTF-8 instead of silently replacing it.
        diagnostics.branch("frame_utf8");
        String text =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(java.nio.ByteBuffer.wrap(body, 0, length))
                        .toString();
        diagnostics.branch("frame_json");
        return json.reader()
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(text);
    }
}
