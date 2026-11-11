package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.*;
import org.streamagent.infrastructure.http.SseFrameBudget;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

class SseFrameBudgetTest {
    static final DefaultDataBufferFactory BUFFERS = DefaultDataBufferFactory.sharedInstance;

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\r"})
    void countsFramesRatherThanResponseAndHandlesEveryTransportSplit(String newline) {
        String frame = "data: 中文🙂" + newline + "data: two" + newline + newline;
        byte[] bytes = frame.repeat(3).getBytes(StandardCharsets.UTF_8);
        int limit = frame.getBytes(StandardCharsets.UTF_8).length;
        for (int split = 0; split <= bytes.length; split++) {
            var budget = new SseFrameBudget(limit);
            var first = BUFFERS.wrap(Arrays.copyOfRange(bytes, 0, split));
            var second = BUFFERS.wrap(Arrays.copyOfRange(bytes, split, bytes.length));
            budget.accept(first);
            budget.accept(second);
            assertEquals(0, first.readPosition());
            assertEquals(0, second.readPosition());
        }
        var budget = new SseFrameBudget(limit);
        for (byte value : bytes) budget.accept(BUFFERS.wrap(new byte[] {value}));
    }

    @Test
    void countsNonAsciiAcrossDataLinesAndRejectsBeforeConsumingTheOffendingBuffer() {
        byte[] frame = "data: 中文\ndata: 中文\n\n".getBytes(StandardCharsets.UTF_8);
        assertTrue(frame.length > "data: 中文\ndata: 中文\n\n".length());
        var budget = new SseFrameBudget(frame.length - 1);
        var buffer = BUFFERS.wrap(frame);
        assertThrows(DataBufferLimitException.class, () -> budget.accept(buffer));
        assertEquals(0, buffer.readPosition());
        new SseFrameBudget(frame.length).accept(buffer);
    }

    @Test
    void countsAnIncompleteFrameAndDoesNotOwnBufferRelease() {
        var nativeBuffer =
                io.netty.buffer.Unpooled.buffer()
                        .writeBytes("prefixdata: oversized".getBytes(StandardCharsets.UTF_8));
        var buffer =
                new NettyDataBufferFactory(io.netty.buffer.UnpooledByteBufAllocator.DEFAULT)
                        .wrap(nativeBuffer);
        buffer.readPosition(6);
        try {
            assertThrows(
                    DataBufferLimitException.class, () -> new SseFrameBudget(8).accept(buffer));
            assertEquals(6, buffer.readPosition());
            assertEquals(1, nativeBuffer.refCnt());
        } finally {
            DataBufferUtils.release(buffer);
        }
        assertEquals(0, nativeBuffer.refCnt());
    }
}
