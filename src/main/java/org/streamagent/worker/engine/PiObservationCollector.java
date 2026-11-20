package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.*;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;

/**
 * One private socket, no TCP/HTTP/RPC frames. Fixed memory/thread/I/O limits; telemetry is
 * optional.
 */
public final class PiObservationCollector implements AutoCloseable {
    public static final int RECORD = 1024, EVENTS = 256, RING = 64;
    private static final Semaphore LISTENERS = new Semaphore(64);
    private static final ThreadPoolExecutor WRITERS =
            new ThreadPoolExecutor(
                    4,
                    4,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(32),
                    Thread.ofPlatform().daemon().name("pi-observation-writer-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());
    private static final Set<String> KINDS =
            Set.of(
                    "session_start",
                    "session_shutdown",
                    "agent_start",
                    "agent_end",
                    "agent_settled",
                    "turn_start",
                    "turn_end",
                    "model_end",
                    "tool_start",
                    "tool_end",
                    "coverage");
    private static final Set<String> FIELDS =
            Set.of(
                    "v",
                    "kind",
                    "seen",
                    "dropped",
                    "invalid",
                    "turn",
                    "stop",
                    "input",
                    "output",
                    "cacheRead",
                    "cacheWrite",
                    "tool",
                    "call",
                    "duration",
                    "status");
    private static final Set<String> STATUS =
            Set.of("ok", "error", "unknown", "completed", "aborted", "settled", "best_effort");
    private final Path path;
    private final ServerSocketChannel listener;
    private SocketChannel peer;
    private final PiObservationStore store;
    private PiObservationStore.Binding binding;
    private final ObjectMapper json = new ObjectMapper();
    private final Set<String> allowed;
    private final ArrayDeque<Map<String, Object>> ring = new ArrayDeque<>();
    private long received,
            invalid,
            oversize,
            evicted,
            pluginDropped,
            pluginSeen,
            pluginInvalid,
            writeDropped;
    private boolean closed, eof, coverage, writing;
    private long revision;
    private long savedRevision;

    public PiObservationCollector(Path path, Set<String> allowed, PiObservationStore store)
            throws IOException {
        if (!LISTENERS.tryAcquire()) throw new IOException("observation capacity");
        this.path = path;
        this.allowed = Set.copyOf(allowed);
        this.store = store;
        ServerSocketChannel channel = null;
        try {
            if (!path.isAbsolute()
                    || path.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                            > 103
                    || Files.isSymbolicLink(path.getParent())
                    || !Files.getPosixFilePermissions(path.getParent())
                            .equals(PosixFilePermissions.fromString("rwx------")))
                throw new IOException("observation path");
            channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            channel.bind(UnixDomainSocketAddress.of(path));
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            listener = channel;
        } catch (IOException | RuntimeException failure) {
            if (channel != null) channel.close();
            LISTENERS.release();
            throw failure;
        }
        Thread.ofVirtual().name("pi-observation-reader").start(this::read);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean PRUNING =
            new java.util.concurrent.atomic.AtomicBoolean();

    public static void maintenance(Runnable prune) {
        if (!PRUNING.compareAndSet(false, true)) return;
        try {
            WRITERS.execute(
                    () -> {
                        try {
                            prune.run();
                        } catch (RuntimeException ignored) {
                        } finally {
                            PRUNING.set(false);
                        }
                    });
        } catch (RejectedExecutionException full) {
            PRUNING.set(false);
        }
    }

    /** Journal validation is metadata I/O and must not block the engine startup thread. */
    public void bindOwned(
            org.streamagent.domain.execution.ExecutionContext context, String physical) {
        try {
            WRITERS.execute(
                    () -> {
                        try {
                            bind(store.bind(context, physical));
                        } catch (RuntimeException unavailable) {
                            close();
                        }
                    });
        } catch (RejectedExecutionException full) {
            synchronized (this) {
                writeDropped++;
            }
        }
    }

    public synchronized void bind(PiObservationStore.Binding value) {
        if (binding != null) throw new IllegalStateException("already bound");
        binding = value;
        revision++;
        schedule();
    }

    private void read() {
        try {
            var connected = listener.accept();
            synchronized (this) {
                if (closed) {
                    connected.close();
                    return;
                }
                peer = connected;
            }
            listener.close();
            var input = Channels.newInputStream(connected);
            var line = new ByteArrayOutputStream();
            int n, total = 0;
            boolean tooBig = false;
            while ((n = input.read()) != -1 && ++total <= EVENTS * RECORD) {
                if (n == '\n') {
                    if (tooBig) {
                        synchronized (this) {
                            oversize++;
                            revision++;
                        }
                    } else accept(line.toByteArray());
                    line.reset();
                    tooBig = false;
                    synchronized (this) {
                        if (received + invalid + oversize >= EVENTS) break;
                    }
                } else if (line.size() < RECORD) line.write(n);
                else tooBig = true;
            }
            synchronized (this) {
                if (tooBig) oversize++;
                else if (line.size() > 0) invalid++;
                eof = true;
                revision++;
                notifyAll();
                schedule();
            }
        } catch (Exception outage) {
            synchronized (this) {
                eof = true;
                revision++;
                notifyAll();
                schedule();
            }
        } finally {
            closeTransport();
        }
    }

    private static Long number(JsonNode n, long max) {
        return n.isIntegralNumber()
                        && n.canConvertToLong()
                        && n.longValue() >= 0
                        && n.longValue() <= max
                ? n.longValue()
                : null;
    }

    private void accept(byte[] bytes) {
        try {
            var n =
                    json.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(bytes);
            if (!n.isObject()
                    || (!n.path("v").isIntegralNumber() || n.path("v").intValue() != 1)
                    || !KINDS.contains(n.path("kind").asText()))
                throw new IllegalArgumentException();
            var keys = n.fieldNames();
            while (keys.hasNext())
                if (!FIELDS.contains(keys.next())) throw new IllegalArgumentException();
            var event = new LinkedHashMap<String, Object>();
            event.put("kind", n.path("kind").asText());
            for (String k : List.of("seen", "dropped", "invalid"))
                if (number(n.path(k), 1000000000) == null) throw new IllegalArgumentException();
            for (String k :
                    List.of("turn", "input", "output", "cacheRead", "cacheWrite", "duration"))
                if (n.has(k)) {
                    var value = number(n.path(k), k.equals("duration") ? 86400000 : 1000000000);
                    if (!n.path(k).isNull() && value == null) throw new IllegalArgumentException();
                    event.put(k, value);
                }
            if (n.has("call")) {
                String c = n.path("call").asText();
                if (!n.path("call").isNull() && !c.matches("[a-f0-9]{64}"))
                    throw new IllegalArgumentException();
                event.put("call", n.path("call").isNull() ? null : c);
            }
            if (n.has("tool")) {
                String t = n.path("tool").asText();
                event.put(
                        "tool",
                        allowed.contains(t)
                                ? t
                                : Set.of("denied_builtin", "unknown").contains(t) ? t : "unknown");
            }
            if (n.has("status")) {
                String s = n.path("status").asText();
                if (!STATUS.contains(s)) throw new IllegalArgumentException();
                event.put("status", s);
            }
            if (n.has("stop")) {
                String s = n.path("stop").asText();
                if (!Set.of("stop", "length", "toolUse", "error", "aborted", "unknown").contains(s))
                    throw new IllegalArgumentException();
                event.put("stop", s);
            }
            synchronized (this) {
                received++;
                event.put("sequence", received);
                event.put("received_at", System.currentTimeMillis());
                if (ring.size() == RING) {
                    ring.removeFirst();
                    evicted++;
                }
                ring.addLast(event);
                pluginSeen = Math.max(pluginSeen, n.path("seen").longValue());
                pluginDropped = Math.max(pluginDropped, n.path("dropped").longValue());
                pluginInvalid = Math.max(pluginInvalid, n.path("invalid").longValue());
                coverage |= n.path("kind").asText().equals("coverage");
                revision++;
                if (coverage || received % 16 == 0) schedule();
            }
        } catch (Exception malformed) {
            synchronized (this) {
                invalid++;
                revision++;
            }
        }
    }

    public synchronized Map<String, Object> snapshot() {
        var result = new LinkedHashMap<String, Object>();
        result.put("schema", 1);
        result.put("events", new ArrayList<>(ring));
        result.put("received", received);
        result.put("invalid", invalid);
        result.put("oversize", oversize);
        result.put("evicted", evicted);
        result.put("plugin_seen", pluginSeen);
        result.put("plugin_dropped", pluginDropped);
        result.put("plugin_invalid", pluginInvalid);
        result.put("write_dropped", writeDropped);
        result.put("coverage_marker_received", coverage);
        result.put("eof", eof);
        result.put("intake_limit_reached", received + invalid + oversize >= EVENTS);
        result.put("beyond_limit_count_known", false);
        result.put("complete_trace", false);
        return result;
    }

    private synchronized void schedule() {
        if (binding == null || writing || savedRevision == revision) return;
        writing = true;
        try {
            WRITERS.execute(
                    () -> {
                        long rev;
                        Map<String, Object> value;
                        PiObservationStore.Binding b;
                        synchronized (this) {
                            rev = revision;
                            value = snapshot();
                            b = binding;
                        }
                        boolean success = false;
                        try {
                            success = store.save(b, value);
                        } catch (Exception ignored) {
                        }
                        synchronized (this) {
                            savedRevision = rev;
                            if (!success) writeDropped++;
                            writing = false;
                            notifyAll();
                            if (revision != rev) schedule();
                        }
                    });
        } catch (RejectedExecutionException full) {
            writing = false;
            writeDropped++;
        }
    }

    private synchronized void closeTransport() {
        try {
            listener.close();
        } catch (IOException ignored) {
        }
        try {
            if (peer != null) peer.close();
        } catch (IOException ignored) {
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    public void close() {
        // Give the independent writer a bounded settlement interval; never await SDK callbacks.
        long flushUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        synchronized (this) {
            while (!eof && !closed && System.nanoTime() < flushUntil)
                try {
                    TimeUnit.NANOSECONDS.timedWait(
                            this, Math.max(1, flushUntil - System.nanoTime()));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
        }
        synchronized (this) {
            if (closed) return;
            closed = true;
            closeTransport();
            revision++;
            schedule();
        }
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        synchronized (this) {
            while (writing && System.nanoTime() < until)
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, Math.max(1, until - System.nanoTime()));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
        }
        LISTENERS.release();
    }
}
