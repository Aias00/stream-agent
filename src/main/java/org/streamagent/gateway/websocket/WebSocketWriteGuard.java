package org.streamagent.gateway.websocket;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** No payload queue; bounds encoded WebSocket payloads while their network writes are pending. */
final class WebSocketWriteGuard extends ChannelDuplexHandler {
    private final long maxFrameBytes, maxPendingBytes, stallNanos;
    private final Observations observations;
    private final LongSupplier clock;
    private long pending, pendingWrites, lastProgress;
    private boolean stopped;
    private ScheduledFuture<?> watchdog;

    WebSocketWriteGuard(
            long maxFrameBytes, long maxPendingBytes, Duration stall, Observations observations) {
        this(maxFrameBytes, maxPendingBytes, stall, observations, System::nanoTime);
    }

    WebSocketWriteGuard(
            long maxFrameBytes,
            long maxPendingBytes,
            Duration stall,
            Observations observations,
            LongSupplier clock) {
        this.maxFrameBytes = maxFrameBytes;
        this.maxPendingBytes = maxPendingBytes;
        this.stallNanos = stall.toNanos();
        this.observations = observations;
        this.clock = clock;
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise original) {
        if (stopped) {
            ReferenceCountUtil.release(message);
            original.tryFailure(new ClosedChannelException());
            return;
        }
        if (!(message instanceof WebSocketFrame frame)) {
            context.write(message, original);
            return;
        }
        int bytes = frame.content().readableBytes();
        if (bytes > maxFrameBytes || bytes > maxPendingBytes - pending) {
            ReferenceCountUtil.release(message);
            fail(context, bytes > maxFrameBytes ? "frame_bytes" : "pending_bytes");
            original.tryFailure(new IOException("WebSocket write byte limit exceeded"));
            return;
        }
        // MonoSendMany reuses a ChannelPromise that does not permit addListener.
        var promise = context.newPromise();
        boolean wasEmpty = pendingWrites == 0;
        pendingWrites++;
        pending += bytes;
        observations.pending.addAndGet(bytes);
        if (wasEmpty) {
            lastProgress = clock.getAsLong();
            schedule(context, stallNanos);
        }
        promise.addListener(
                completed -> {
                    if (!stopped) {
                        pendingWrites--;
                        pending -= bytes;
                        observations.pending.addAndGet(-bytes);
                        if (!completed.isSuccess()) fail(context, "write_failure");
                        else {
                            lastProgress = clock.getAsLong();
                            if (pendingWrites == 0) cancelWatchdog();
                        }
                    }
                    if (completed.isSuccess()) original.trySuccess();
                    else original.tryFailure(completed.cause());
                });
        context.write(message, promise);
    }

    private void schedule(ChannelHandlerContext context, long delay) {
        watchdog =
                context.executor()
                        .schedule(
                                () -> {
                                    watchdog = null;
                                    if (stopped || pendingWrites == 0) return;
                                    long remaining =
                                            stallNanos - (clock.getAsLong() - lastProgress);
                                    if (remaining <= 0) fail(context, "write_stall");
                                    else schedule(context, remaining);
                                },
                                delay,
                                TimeUnit.NANOSECONDS);
    }

    private void fail(ChannelHandlerContext context, String reason) {
        if (stopped) return;
        observations.closed(reason).increment();
        stop();
        context.close();
    }

    private void cancelWatchdog() {
        if (watchdog != null) {
            watchdog.cancel(false);
            watchdog = null;
        }
    }

    private void stop() {
        stopped = true;
        cancelWatchdog();
        pendingWrites = 0;
        if (pending != 0) {
            observations.pending.addAndGet(-pending);
            pending = 0;
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        stop();
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) throws Exception {
        stop();
        super.channelInactive(context);
    }

    static final class Observations {
        final AtomicLong pending = new AtomicLong();
        final Counter frame, bytes, stall, failure;

        Observations(MeterRegistry registry) {
            registry.gauge("agent.gateway.ws.transport.pending.bytes", pending);
            frame = registry.counter("agent.gateway.ws.transport.closed", "reason", "frame_bytes");
            bytes =
                    registry.counter(
                            "agent.gateway.ws.transport.closed", "reason", "pending_bytes");
            stall = registry.counter("agent.gateway.ws.transport.closed", "reason", "write_stall");
            failure =
                    registry.counter(
                            "agent.gateway.ws.transport.closed", "reason", "write_failure");
        }

        Counter closed(String reason) {
            return switch (reason) {
                case "frame_bytes" -> frame;
                case "pending_bytes" -> bytes;
                case "write_stall" -> stall;
                default -> failure;
            };
        }
    }
}
