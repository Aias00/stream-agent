package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.infrastructure.persistence.EngineHostPoolStore.*;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Bounded private control and distinct per-run bridged ACP JSON-RPC data streams. */
public final class EngineHostPoolControl {
    private final ObjectMapper json;

    public EngineHostPoolControl(ObjectMapper json) {
        this.json = json;
    }

    public JsonNode request(Path root, Host host, String operation, Lease lease)
            throws IOException {
        var message =
                json.createObjectNode()
                        .put("v", 1)
                        .put("op", operation)
                        .put("hostId", host.id())
                        .put("hostGeneration", Long.toString(host.generation()));
        if (lease != null)
            message.put("slot", lease.slot())
                    .put("leaseGeneration", Long.toString(lease.generation()))
                    .put("runId", lease.runId())
                    .put("partition", lease.partition());
        byte[] bytes = (message + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 4096) throw new IOException("control frame exceeds bound");
        Path path = root.resolve("control.sock");
        EngineHostPoolSettings.socket(path);
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            var result =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    channel.connect(UnixDomainSocketAddress.of(path));
                                    var out = output(channel);
                                    out.write(bytes);
                                    out.flush();
                                    byte[] line =
                                            line(
                                                    new BufferedInputStream(input(channel), 8192),
                                                    32768);
                                    if (line == null) throw new IOException("control EOF");
                                    JsonNode value = frame(json, line);
                                    if (!value.isObject()
                                            || !value.path("ok").isBoolean()
                                            || !value.path("ok").booleanValue())
                                        throw new IOException(
                                                "supervisor control rejected: "
                                                        + value.path("code").asText("unknown"));
                                    if (!value.path("hostId").isTextual()
                                            || !value.path("hostGeneration").isTextual()
                                            || !value.path("hostId").asText().equals(host.id())
                                            || !value.path("hostGeneration")
                                                    .asText()
                                                    .equals(Long.toString(host.generation())))
                                        throw new IOException("supervisor host identity fenced");
                                    return value;
                                } catch (IOException e) {
                                    throw new CompletionException(e);
                                }
                            },
                            ThreadPerTask.EXECUTOR);
            try {
                return result.get(10000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("control interrupted", e);
            } catch (ExecutionException e) {
                throw new IOException("control failed", e.getCause());
            } catch (TimeoutException e) {
                throw new IOException("control timed out", e);
            }
        }
    }

    private static final class ThreadPerTask {
        static final Executor EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    }

    public AcpContainerEngine.BridgeConnection attach(Path root, JsonNode response, Lease lease)
            throws IOException {
        if (!response.path("slot").isIntegralNumber()
                || !response.path("slot").canConvertToInt()
                || !response.path("runId").isTextual()
                || !response.path("leaseGeneration").isTextual()
                || !response.path("dataPath").isTextual()
                || response.path("slot").asInt(-1) != lease.slot()
                || !response.path("runId").asText().equals(lease.runId())
                || !response.path("leaseGeneration")
                        .asText()
                        .equals(Long.toString(lease.generation())))
            throw new IOException("data identity fenced");
        Path socket = Path.of(response.path("dataPath").asText(""));
        EngineHostPoolSettings.socket(socket);
        if (!socket.getParent().equals(root)
                || !socket.getFileName()
                        .toString()
                        .matches("d-" + lease.slot() + "-[a-f0-9]{24}\\.sock"))
            throw new IOException("forged data path");
        var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.connect(UnixDomainSocketAddress.of(socket));
            return connection(channel, json);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** No Channels stream adapters: read and write must not share a blocking monitor. */
    static InputStream input(SocketChannel channel) {
        return new InputStream() {
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
            }

            public int read(byte[] b, int offset, int len) throws IOException {
                if (len == 0) return 0;
                return channel.read(ByteBuffer.wrap(b, offset, len));
            }

            public void close() throws IOException {
                channel.close();
            }
        };
    }

    static OutputStream output(SocketChannel channel) {
        return new OutputStream() {
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b});
            }

            public void write(byte[] b, int offset, int len) throws IOException {
                var buffer = ByteBuffer.wrap(b, offset, len);
                while (buffer.hasRemaining()) channel.write(buffer);
            }

            public void close() throws IOException {
                channel.close();
            }
        };
    }

    static AcpContainerEngine.BridgeConnection connection(
            SocketChannel channel, ObjectMapper json) {
        InputStream raw = new BufferedInputStream(input(channel), 8192);
        OutputStream wire = output(channel);
        // The wrapper is engine-neutral; ACP remains owned by acpx and AcpBridgeProtocol.
        InputStream decoded =
                new InputStream() {
                    ByteArrayInputStream pending = new ByteArrayInputStream(new byte[0]);

                    public int read() throws IOException {
                        byte[] b = new byte[1];
                        return read(b, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(b[0]);
                    }

                    public int read(byte[] b, int offset, int len) throws IOException {
                        if (len == 0) return 0;
                        if (pending.available() == 0) {
                            byte[] bytes = line(raw, AcpBridgeProtocol.MAX_FRAME_BYTES);
                            if (bytes == null) return -1;
                            var frame = frame(json, bytes);
                            if (!frame.isObject()
                                    || frame.size() != 3
                                    || !frame.path("jsonrpc").isTextual()
                                    || !frame.path("jsonrpc").asText().equals("2.0")
                                    || !frame.path("method")
                                            .asText()
                                            .equals("streamagent/acp-bridge")
                                    || !frame.path("params").isObject())
                                throw new IOException("invalid bridged ACP envelope");
                            pending =
                                    new ByteArrayInputStream(
                                            (frame.get("params") + "\n")
                                                    .getBytes(StandardCharsets.UTF_8));
                        }
                        return pending.read(b, offset, len);
                    }
                };
        OutputStream encoded =
                new OutputStream() {
                    final ByteArrayOutputStream pending = new ByteArrayOutputStream();

                    public synchronized void write(int value) throws IOException {
                        if (value != '\n') {
                            if (pending.size() >= AcpBridgeProtocol.MAX_FRAME_BYTES)
                                throw new IOException("ACP frame limit");
                            pending.write(value);
                            return;
                        }
                        var params = frame(json, pending.toByteArray());
                        pending.reset();
                        if (!params.isObject()) throw new IOException("invalid ACP command");
                        byte[] bytes =
                                (json.createObjectNode()
                                                        .put("jsonrpc", "2.0")
                                                        .put("method", "streamagent/acp-bridge")
                                                        .set("params", params)
                                                + "\n")
                                        .getBytes(StandardCharsets.UTF_8);
                        if (bytes.length > AcpBridgeProtocol.MAX_FRAME_BYTES)
                            throw new IOException("ACP envelope exceeds bound");
                        wire.write(bytes);
                    }

                    public synchronized void write(byte[] b, int offset, int len)
                            throws IOException {
                        for (int i = offset; i < offset + len; i++) write(Byte.toUnsignedInt(b[i]));
                    }

                    public void flush() throws IOException {
                        wire.flush();
                    }

                    public void close() throws IOException {
                        channel.shutdownOutput();
                    }
                };
        return new AcpContainerEngine.BridgeConnection() {
            public InputStream input() {
                return decoded;
            }

            public OutputStream output() {
                return encoded;
            }

            public boolean isAlive() {
                return channel.isOpen();
            }

            // Socket close is not physical cleanup; EngineHostPool adds that proof.
            public boolean stop(boolean force) {
                close();
                return false;
            }

            public void close() {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
            }
        };
    }

    static byte[] line(InputStream in, int max) throws IOException {
        var out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return out.toByteArray();
            if (out.size() >= max) throw new IOException("frame limit");
            out.write(b);
        }
        if (out.size() > 0) throw new IOException("truncated frame");
        return null;
    }

    static String strict(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IOException("invalid UTF-8", e);
        }
    }

    private static JsonNode frame(ObjectMapper json, byte[] bytes) throws IOException {
        JsonNode value =
                json.reader()
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .readTree(strict(bytes));
        if (value == null) throw new IOException("empty frame");
        return value;
    }
}
