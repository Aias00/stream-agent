package org.streamagent.infrastructure.http;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;

/**
 * Per-stream wire-frame byte budget. Recognizes LF, CRLF and CR empty-line boundaries, including
 * boundaries split across buffers. Does not parse fields or JSON, move buffer positions, copy
 * bytes, or release buffers. The caller owns release on error/cancellation. Use one instance per
 * serialized stream; this does not bound transport or total connection memory.
 */
public final class SseFrameBudget {
    private final int limit;
    private long bytes;
    private boolean lineHasContent, afterCr, resetAfterCr;

    public SseFrameBudget(int limit) {
        if (limit < 1) throw new IllegalArgumentException("positive SSE frame limit required");
        this.limit = limit;
    }

    public void accept(DataBuffer buffer) {
        for (int i = buffer.readPosition(); i < buffer.writePosition(); i++) {
            byte value = buffer.getByte(i);
            if (afterCr) {
                afterCr = false;
                if (value == '\n') {
                    count();
                    if (resetAfterCr) bytes = 0;
                    resetAfterCr = false;
                    continue;
                }
                if (resetAfterCr) bytes = 0;
                resetAfterCr = false;
            }
            count();
            if (value == '\r') {
                resetAfterCr = !lineHasContent;
                lineHasContent = false;
                afterCr = true;
            } else if (value == '\n') {
                if (!lineHasContent) bytes = 0;
                lineHasContent = false;
            } else lineHasContent = true;
        }
    }

    private void count() {
        if (++bytes > limit)
            throw new DataBufferLimitException("SSE frame exceeds configured byte limit");
    }
}
