package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Linux-only authenticated per-Run channels; the local launch command is never executed. */
public class PiContainerRuntime implements PiProcessTransport {
    private PiObservationStore observations;

    public PiContainerRuntime withObservations(PiObservationStore value) {
        observations = java.util.Objects.requireNonNull(value);
        return this;
    }

    private final EngineContainerLifecycle containers;
    private final DurableStore store;
    private final SandboxExecutions journal;
    private final ObjectMapper json;
    private final EngineContainerIdentity identity;

    public PiContainerRuntime(
            EngineContainerLifecycle containers,
            DurableStore store,
            SandboxExecutions journal,
            ObjectMapper json) {
        this(containers, store, journal, json, EngineContainerIdentity.defaults());
    }

    public PiContainerRuntime(
            EngineContainerLifecycle containers,
            DurableStore store,
            SandboxExecutions journal,
            ObjectMapper json,
            EngineContainerIdentity identity) {
        this.containers = containers;
        this.store = store;
        this.journal = journal;
        this.json = json;
        this.identity = identity;
    }

    public static void requirePlatform() {
        EngineContainerIdentity.defaults().requirePlatform();
    }

    @Override
    public Handle start(
            ProcessBuilder ignored,
            Path directory,
            String model,
            RunModelProxy.Grant grant,
            EngineToolServer tools,
            Set<String> allowedTools,
            ExecutionContext context)
            throws IOException {
        identity.requirePlatform();
        context.checkActive();
        var run = store.run(context.runId());
        if (run == null
                || run.epoch() != context.epoch()
                || !run.sessionId().equals(context.sessionId())
                || !store.active(run))
            throw new java.util.concurrent.CancellationException("engine container owner fenced");
        if ((int) Files.getAttribute(directory, "unix:uid") != identity.uid())
            throw new IllegalArgumentException("Pi container directory must belong to the Worker");
        Path channels =
                Files.createDirectory(
                        directory.resolve("channels"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        var relays = new ArrayList<EngineSocketRelay>();
        EngineContainerLifecycle.Attempt attempt = null;
        PiObservationCollector collector = null;
        try {
            relays.add(
                    new EngineSocketRelay(channels.resolve("model.sock"), target(grant.baseUrl())));
            var manifest = json.createObjectNode();
            manifest.putObject("model").put("name", model).put("token", grant.token());
            if (tools != null) {
                var m = tools.manifest();
                relays.add(
                        new EngineSocketRelay(
                                channels.resolve("mcp.sock"), target((String) m.get("url"))));
                var entry = manifest.putObject("tools").put("token", (String) m.get("token"));
                var names = entry.putArray("names");
                allowedTools.stream().sorted().forEach(names::add);
            }
            privateFile(channels.resolve("manifest.json"), json.writeValueAsString(manifest));
            if (Files.exists(directory.resolve("system-prompt.txt")))
                privateFile(
                        channels.resolve("system-prompt.txt"),
                        Files.readString(directory.resolve("system-prompt.txt")));
            if (observations != null) {
                try {
                    collector =
                            new PiObservationCollector(
                                    channels.resolve("o.sock"), allowedTools, observations);
                } catch (IOException | RuntimeException unavailable) {
                    /* best effort, RPC remains unchanged */
                }
            }
            context.checkActive();
            attempt = containers.startWithChannels(run, context.deadlineNanos(), channels);
            EngineContainerLifecycle.Attempt launched = attempt;
            PiObservationCollector reporting = collector;
            if (reporting != null) {
                try {
                    reporting.bindOwned(context, launched.id());
                } catch (RuntimeException fenced) {
                    reporting.close();
                }
            }
            return new Handle() {
                final AtomicBoolean closed = new AtomicBoolean();

                @Override
                public Process process() {
                    return launched.process();
                }

                @Override
                public String executionId() {
                    return launched.id();
                }

                @Override
                public void beforeClose(Runnable capture) {
                    launched.beforeClose(capture);
                }

                @Override
                public org.streamagent.domain.execution.EngineEvent.Code exitFailure() {
                    return launched.exitFailure();
                }

                @Override
                public boolean stop() {
                    close();
                    return "CLEANED".equals(journal.find(launched.id()).status());
                }

                @Override
                public void close() {
                    if (!closed.compareAndSet(false, true)) return;
                    if (reporting != null) reporting.close();
                    grant.close();
                    if (tools != null) tools.close();
                    relays.forEach(EngineSocketRelay::close);
                    try {
                        launched.close();
                    } finally {
                        clean(channels);
                    }
                }
            };
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("engine container startup interrupted");
        } finally {
            if (attempt == null) {
                if (collector != null) collector.close();
                relays.forEach(EngineSocketRelay::close);
                clean(channels);
            }
        }
    }

    private static InetSocketAddress target(String url) {
        URI uri = URI.create(url);
        if (!"http".equals(uri.getScheme())
                || !"127.0.0.1".equals(uri.getHost())
                || uri.getPort() < 1)
            throw new IllegalArgumentException("engine channel target must be fixed loopback");
        return new InetSocketAddress("127.0.0.1", uri.getPort());
    }

    private static void privateFile(Path file, String value) throws IOException {
        Files.writeString(file, value, StandardOpenOption.CREATE_NEW);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    private static void clean(Path directory) {
        for (String name :
                List.of("manifest.json", "system-prompt.txt", "model.sock", "mcp.sock", "o.sock"))
            try {
                Files.deleteIfExists(directory.resolve(name));
            } catch (IOException ignored) {
            }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
        }
    }
}
