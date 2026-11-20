package org.streamagent.worker.engine;

import java.io.IOException;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Fixed loopback target over a private Unix socket; never a caller-selected TCP forward proxy. */
public final class EngineSocketRelay implements AutoCloseable {
    private final Path socket;
    private final ServerSocketChannel listener;
    private final Set<SocketChannel> channels = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(4);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final InetSocketAddress target;

    public EngineSocketRelay(Path socket, InetSocketAddress target) throws IOException {
        if (target.isUnresolved()
                || !target.getAddress().isLoopbackAddress()
                || target.getPort() < 1
                || !socket.isAbsolute())
            throw new IllegalArgumentException(
                    "relay requires fixed loopback target and absolute socket");
        this.socket = socket;
        this.target = target;
        // The owner must create a dedicated directory; never change permissions on a shared path.
        var parent = socket.getParent();
        if (Files.isSymbolicLink(parent)
                || !Files.getPosixFilePermissions(parent)
                        .equals(PosixFilePermissions.fromString("rwx------")))
            throw new IllegalArgumentException("relay directory must be private");
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            listener.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException | RuntimeException failure) {
            listener.close();
            throw failure;
        }
        Thread.ofVirtual().name("engine-socket-accept").start(this::accept);
    }

    private void accept() {
        while (!closed.get()) {
            try {
                SocketChannel incoming = listener.accept();
                if (!permits.tryAcquire()) {
                    incoming.close();
                    continue;
                }
                synchronized (channels) {
                    if (closed.get()) {
                        incoming.close();
                        permits.release();
                        return;
                    }
                    channels.add(incoming);
                }
                Thread.ofVirtual().name("engine-socket-connect").start(() -> connect(incoming));
            } catch (IOException failure) {
                close();
            }
        }
    }

    private void connect(SocketChannel incoming) {
        SocketChannel outgoing = null;
        try {
            outgoing = SocketChannel.open();
            synchronized (channels) {
                if (closed.get()) return;
                channels.add(outgoing);
            }
            outgoing.socket().connect(target, 3000);
            SocketChannel peer = outgoing;
            var response =
                    Thread.ofVirtual()
                            .name("engine-socket-response")
                            .start(() -> copy(peer, incoming));
            copy(incoming, outgoing);
            response.join();
        } catch (IOException ignored) {
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            disconnect(incoming);
            if (outgoing != null) disconnect(outgoing);
            permits.release();
        }
    }

    private static void copy(SocketChannel from, SocketChannel to) {
        var buffer = java.nio.ByteBuffer.allocate(16384);
        try {
            while (from.read(buffer) != -1) {
                buffer.flip();
                while (buffer.hasRemaining()) to.write(buffer);
                buffer.clear();
            }
            to.shutdownOutput();
        } catch (IOException failure) {
            try {
                from.close();
            } catch (IOException ignored) {
            }
            try {
                to.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void disconnect(SocketChannel channel) {
        channels.remove(channel);
        try {
            channel.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            listener.close();
        } catch (IOException ignored) {
        }
        synchronized (channels) {
            channels.forEach(this::disconnect);
        }
        try {
            Files.deleteIfExists(socket);
        } catch (IOException ignored) {
        }
    }
}
