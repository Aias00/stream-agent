package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import io.netty.util.ReferenceCountUtil;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class SseWriteGuardTest {
    @Test
    void transportTimingEndsOnWritePromiseAndIncludesFailures() {
        try (var f = new Fixture(32)) {
            var success =
                    f.meters
                            .get("agent.api.stream.transport.write.duration")
                            .tags("part", "body", "outcome", "success")
                            .timer();
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(1));
            f.advance(40);
            assertEquals(0, success.count(), "Enqueue is not write completion");
            f.holder.complete();
            assertEquals(1, success.count());
            assertEquals(40, success.totalTime(TimeUnit.MILLISECONDS), .001);
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(2));
            f.advance(20);
            f.holder.fail();
            var error =
                    f.meters
                            .get("agent.api.stream.transport.write.duration")
                            .tags("part", "body", "outcome", "error")
                            .timer();
            assertEquals(1, error.count());
            assertEquals(20, error.totalTime(TimeUnit.MILLISECONDS), .001);
        }
    }

    @Test
    void byteBudgetRejectsWithoutRetainingRejectedBufferAndDoesNotAffectAnotherStream() {
        try (var first = new Fixture(8);
                var second = new Fixture(8)) {
            var held = Unpooled.buffer().writeLong(1);
            first.channel.writeAndFlush(held);
            assertEquals(8, first.observations.pending.get());
            var rejected = Unpooled.buffer().writeByte(1);
            var promise = first.channel.writeAndFlush(rejected);
            assertFalse(promise.isSuccess());
            assertEquals(0, rejected.refCnt());
            assertFalse(first.channel.isActive());
            assertEquals(0, held.refCnt());
            assertEquals(0, first.observations.pending.get());
            assertEquals(1, first.count("pending_bytes"));
            assertTrue(second.channel.isActive());
        }
    }

    @Test
    void watchdogTracksWriteCompletionProgressAndDoesNotTimeOutIdleModel() {
        try (var f = new Fixture(32)) {
            f.advance(1000);
            assertTrue(f.channel.isActive());
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(1));
            f.advance(60);
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(2));
            f.holder.complete();
            f.advance(60);
            assertTrue(f.channel.isActive(), "a completed write resets the progress deadline");
            f.advance(40);
            assertFalse(f.channel.isActive());
            assertEquals(1, f.count("write_stall"));
            assertEquals(0, f.observations.pending.get());
        }
    }

    @Test
    void completedWritesCancelWatchdogAndNewWritesGetTheirOwnDeadline() {
        try (var f = new Fixture(32)) {
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(1));
            f.advance(60);
            f.holder.complete();
            f.advance(1000);
            assertTrue(f.channel.isActive());
            assertEquals(0, f.observations.pending.get());
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(2));
            f.advance(99);
            assertTrue(f.channel.isActive());
            f.advance(1);
            assertFalse(f.channel.isActive());
        }
    }

    @Test
    void writeFailureReleasesBudgetAndClosesOnlyThisChannel() {
        try (var f = new Fixture(32)) {
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(1));
            f.holder.fail();
            assertFalse(f.channel.isActive());
            assertEquals(1, f.count("write_failure"));
            assertEquals(0, f.observations.pending.get());
        }
    }

    @Test
    void zeroBodyTrailerStillHasAWriteDeadline() {
        try (var f = new Fixture(32)) {
            f.holder.holdMetadata = true;
            f.channel.writeAndFlush(new DefaultLastHttpContent(Unpooled.buffer(0)));
            assertEquals(
                    0,
                    f.observations.pending.get(),
                    "HTTP framing is not included in the body byte gauge");
            f.advance(100);
            assertFalse(f.channel.isActive());
            assertEquals(1, f.count("write_stall"));
        }
    }

    @Test
    void removingGuardCancelsWatchdogAndLateCompletionsCannotAffectNextResponse() {
        try (var f = new Fixture(32)) {
            f.channel.writeAndFlush(Unpooled.buffer().writeLong(1));
            f.channel.pipeline().remove(f.guard);
            assertEquals(0, f.observations.pending.get());
            f.holder.complete();
            f.advance(1000);
            assertTrue(f.channel.isActive());
            assertEquals(0, f.observations.pending.get());
            var ordinary = Unpooled.buffer(64).writeZero(64);
            f.channel.writeAndFlush(ordinary);
            f.holder.complete();
            assertTrue(f.channel.isActive());
            assertEquals(0, f.count("pending_bytes"));
        }
    }

    @Test
    void errorResponsesAtEventsPathAreNotClassifiedAsSse() {
        try (var f = new Fixture(8)) {
            var response =
                    new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.UNAUTHORIZED);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/problem+json");
            f.channel.writeOutbound(response);
            f.channel.writeAndFlush(Unpooled.buffer(64).writeZero(64));
            f.advance(1000);
            assertTrue(f.channel.isActive());
            assertEquals(0, f.observations.pending.get());
            f.holder.complete();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final SseWriteGuard.Observations observations = new SseWriteGuard.Observations(meters);
        final AtomicLong clock = new AtomicLong();
        final HeldWrites holder = new HeldWrites();
        final SseWriteGuard guard;
        final EmbeddedChannel channel;

        Fixture(long bytes) {
            guard = new SseWriteGuard(bytes, Duration.ofMillis(100), observations, clock::get);
            channel = new EmbeddedChannel(holder, guard);
            var response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream;charset=UTF-8");
            channel.writeOutbound(response);
        }

        void advance(long millis) {
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            channel.runPendingTasks();
        }

        double count(String reason) {
            return meters.get("agent.api.stream.transport.closed")
                    .tag("reason", reason)
                    .counter()
                    .count();
        }

        public void close() {
            channel.finishAndReleaseAll();
            meters.close();
        }
    }

    private static final class HeldWrites extends ChannelOutboundHandlerAdapter {
        final ArrayDeque<Object[]> writes = new ArrayDeque<>();
        boolean holdMetadata;

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof io.netty.buffer.ByteBuf || holdMetadata)
                writes.add(new Object[] {message, promise});
            else context.write(message, promise);
        }

        void complete() {
            var write = writes.remove();
            ReferenceCountUtil.release(write[0]);
            ((ChannelPromise) write[1]).trySuccess();
        }

        void fail() {
            var write = writes.remove();
            ReferenceCountUtil.release(write[0]);
            ((ChannelPromise) write[1]).tryFailure(new IOException("test write failure"));
        }

        @Override
        public void close(ChannelHandlerContext context, ChannelPromise promise) {
            while (!writes.isEmpty()) fail();
            context.close(promise);
        }
    }
}
