package org.streamagent.gateway.websocket;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.util.ReferenceCountUtil;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class WebSocketWriteGuardTest {
    @Test
    void actualUtf8PayloadLimitReleasesOnlyTheRejectedFrameReference() {
        try (var f = new Fixture(8, 16)) {
            var frame = new TextWebSocketFrame("食食食");
            frame.retain();
            var promise = f.channel.writeAndFlush(frame);
            assertTrue(promise.isDone());
            assertFalse(promise.isSuccess());
            assertEquals(1, frame.refCnt());
            frame.release();
            assertEquals(1, f.count("frame_bytes"));
            assertFalse(f.channel.isActive());
        }
    }

    @Test
    void pendingBudgetIsIndependentPerConnectionAndReturnedOnFailure() {
        try (var first = new Fixture(8, 8);
                var second = new Fixture(8, 8)) {
            var held = new BinaryWebSocketFrame(Unpooled.buffer().writeLong(1));
            held.retain();
            first.channel.writeAndFlush(held);
            assertEquals(8, first.observations.pending.get());
            var rejected = new BinaryWebSocketFrame(Unpooled.buffer().writeByte(1));
            rejected.retain();
            first.channel.writeAndFlush(rejected);
            assertEquals(1, held.refCnt());
            assertEquals(1, rejected.refCnt());
            held.release();
            rejected.release();
            assertEquals(0, first.observations.pending.get());
            assertEquals(1, first.count("pending_bytes"));
            assertTrue(second.channel.isActive());
        }
    }

    @Test
    void idleAndHandshakeWritesDoNotStartAWebSocketWatchdog() {
        try (var f = new Fixture(8, 16)) {
            f.channel.writeOutbound(
                    new DefaultFullHttpResponse(
                            HttpVersion.HTTP_1_1,
                            HttpResponseStatus.BAD_REQUEST,
                            Unpooled.buffer(100).writeZero(100)));
            f.advance(1000);
            assertTrue(f.channel.isActive());
            assertEquals(0, f.observations.pending.get());
            f.channel.writeAndFlush(new TextWebSocketFrame("ready"));
            f.holder.complete();
            f.advance(1000);
            assertTrue(f.channel.isActive());
        }
    }

    @Test
    void onlySuccessfulWriteCompletionsResetTheStallDeadline() {
        try (var f = new Fixture(8, 32)) {
            f.channel.writeAndFlush(new TextWebSocketFrame("first"));
            f.advance(60);
            f.channel.writeAndFlush(new TextWebSocketFrame("second"));
            f.holder.complete();
            f.advance(60);
            assertTrue(f.channel.isActive());
            f.advance(40);
            assertFalse(f.channel.isActive());
            assertEquals(1, f.count("write_stall"));
            assertEquals(0, f.observations.pending.get());
        }
    }

    @Test
    void zeroPayloadControlWriteStillHasADeadlineAndRemovalIgnoresLateCompletion() {
        try (var f = new Fixture(8, 16)) {
            f.channel.writeAndFlush(new PingWebSocketFrame(Unpooled.buffer(0)));
            f.advance(100);
            assertEquals(1, f.count("write_stall"));
        }
        try (var f = new Fixture(8, 16)) {
            f.channel.writeAndFlush(new TextWebSocketFrame("later"));
            f.channel.pipeline().remove(f.guard);
            f.holder.complete();
            f.advance(1000);
            assertTrue(f.channel.isActive());
            assertEquals(0, f.observations.pending.get());
        }
    }

    @Test
    void writeFailureClosesAndReturnsAllPendingBudget() {
        try (var f = new Fixture(8, 16)) {
            f.channel.writeAndFlush(new TextWebSocketFrame("failed"));
            f.holder.fail();
            assertFalse(f.channel.isActive());
            assertEquals(1, f.count("write_failure"));
            assertEquals(0, f.observations.pending.get());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final WebSocketWriteGuard.Observations observations =
                new WebSocketWriteGuard.Observations(meters);
        final AtomicLong clock = new AtomicLong();
        final HeldWrites holder = new HeldWrites();
        final WebSocketWriteGuard guard;
        final EmbeddedChannel channel;

        Fixture(int frame, long pending) {
            guard =
                    new WebSocketWriteGuard(
                            frame, pending, Duration.ofMillis(100), observations, clock::get);
            channel = new EmbeddedChannel(holder, guard);
        }

        void advance(long millis) {
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            channel.runPendingTasks();
        }

        double count(String reason) {
            return meters.get("agent.gateway.ws.transport.closed")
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
        final ArrayDeque<Object[]> held = new ArrayDeque<>();

        @Override
        public void write(ChannelHandlerContext ctx, Object value, ChannelPromise promise) {
            if (value instanceof WebSocketFrame) held.add(new Object[] {value, promise});
            else ctx.write(value, promise);
        }

        void complete() {
            var value = held.remove();
            ReferenceCountUtil.release(value[0]);
            ((ChannelPromise) value[1]).trySuccess();
        }

        void fail() {
            var value = held.remove();
            ReferenceCountUtil.release(value[0]);
            ((ChannelPromise) value[1]).tryFailure(new IOException("fixture write failed"));
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            while (!held.isEmpty()) fail();
            ctx.close(promise);
        }
    }
}
