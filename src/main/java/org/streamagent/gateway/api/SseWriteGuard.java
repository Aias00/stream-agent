package org.streamagent.gateway.api;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** No application queue: bounds encoded body bytes and watches completion of response writes. */
final class SseWriteGuard extends ChannelDuplexHandler {
    private final long maxPendingBytes, stallNanos;
    private final Observations observations;
    private final LongSupplier clock;
    private long pending, lastProgress, pendingWrites;
    private boolean sse, stopped;
    private ScheduledFuture<?> watchdog;

    SseWriteGuard(long maxPendingBytes, Duration writeStall, Observations observations) {
        this(maxPendingBytes, writeStall, observations, System::nanoTime);
    }

    SseWriteGuard(
            long maxPendingBytes,
            Duration writeStall,
            Observations observations,
            LongSupplier clock) {
        if (maxPendingBytes <= 0 || writeStall.isNegative() || writeStall.isZero())
            throw new IllegalArgumentException("SSE write limits must be positive");
        this.maxPendingBytes = maxPendingBytes;
        this.stallNanos = writeStall.toNanos();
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
        if (message instanceof HttpResponse response) {
            String contentType = response.headers().get(HttpHeaderNames.CONTENT_TYPE, "");
            sse =
                    response.status().code() >= 200
                            && response.status().code() < 300
                            && contentType
                                    .split(";", 2)[0]
                                    .trim()
                                    .toLowerCase(Locale.ROOT)
                                    .equals("text/event-stream");
        }
        if (!sse) {
            context.write(message, original);
            return;
        }
        int bytes = size(message);
        if (bytes > maxPendingBytes - pending) {
            ReferenceCountUtil.release(message);
            fail(context, "pending_bytes");
            original.tryFailure(new IOException("SSE pending write byte limit exceeded"));
            return;
        }
        // Reactor Netty's MonoSendMany reuses a ChannelPromise whose addListener is unsupported.
        // A real per-write promise gives us completion ownership, then forwards exactly one result.
        ChannelPromise promise = context.newPromise();
        int part =
                message instanceof HttpResponse
                        ? 0
                        : message instanceof io.netty.handler.codec.http.LastHttpContent ? 2 : 1;
        long began = clock.getAsLong();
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
                    observations.write(
                            part, completed.isSuccess(), Math.max(0, clock.getAsLong() - began));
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

    private static int size(Object message) {
        if (message instanceof ByteBuf buffer) return buffer.readableBytes();
        if (message instanceof ByteBufHolder holder) return holder.content().readableBytes();
        return 0;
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
        // This is the response's channel: an HTTP/2 child closes without touching sibling streams.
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
    public void channelInactive(ChannelHandlerContext context) throws Exception {
        stop();
        super.channelInactive(context);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        stop();
    }

    static final class Observations {
        final AtomicLong pending = new AtomicLong();
        private final Counter pendingLimit, stall, failure;
        private final io.micrometer.core.instrument.Timer[][] writes =
                new io.micrometer.core.instrument.Timer[3][2];

        Observations(MeterRegistry registry) {
            registry.gauge("agent.api.stream.transport.pending.bytes", pending);
            pendingLimit =
                    registry.counter(
                            "agent.api.stream.transport.closed", "reason", "pending_bytes");
            stall = registry.counter("agent.api.stream.transport.closed", "reason", "write_stall");
            failure =
                    registry.counter(
                            "agent.api.stream.transport.closed", "reason", "write_failure");
            for (int part = 0; part < 3; part++)
                for (int outcome = 0; outcome < 2; outcome++)
                    writes[part][outcome] =
                            io.micrometer.core.instrument.Timer.builder(
                                            "agent.api.stream.transport.write.duration")
                                    .tags(
                                            "part",
                                            new String[] {"headers", "body", "trailer"}[part],
                                            "outcome",
                                            outcome == 0 ? "success" : "error")
                                    .description(
                                            "Server write promise completion; not client receipt or"
                                                    + " business acknowledgement")
                                    .minimumExpectedValue(Duration.ofMillis(1))
                                    .maximumExpectedValue(Duration.ofMinutes(5))
                                    .publishPercentileHistogram()
                                    .register(registry);
        }

        void write(int part, boolean success, long elapsed) {
            try {
                writes[part][success ? 0 : 1].record(elapsed, TimeUnit.NANOSECONDS);
            } catch (RuntimeException ignored) {
            }
        }

        Counter closed(String reason) {
            return switch (reason) {
                case "pending_bytes" -> pendingLimit;
                case "write_stall" -> stall;
                default -> failure;
            };
        }
    }
}
