package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.*;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.observability.FailureDiagnostics;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;

class FailureDiagnosticsTest {
    private static final String SECRET = "PROMPT_SECRET_api_key_SQL_parameter";

    private static final class MessageForbiddenSql extends SQLException {
        MessageForbiddenSql(String state, int code) {
            super(SECRET, state, code);
        }

        @Override
        public String getMessage() {
            throw new AssertionError("diagnostics must not read messages");
        }

        @Override
        public String toString() {
            throw new AssertionError("diagnostics must not render Throwable");
        }
    }

    private static StackTraceElement source(String method, String file) {
        return new StackTraceElement(
                "org.streamagent.infrastructure.persistence.DurableStore", method, file, 123);
    }

    @Test
    void extractsSqlNextExceptionAndTrustedSourceWithoutMessagesOrFilenames() {
        var wrapper = new IllegalStateException(SECRET);
        var sql = new MessageForbiddenSql("HY000", 0);
        var detail = new MessageForbiddenSql("40001", 1213);
        sql.setNextException(detail);
        wrapper.initCause(sql);
        wrapper.setStackTrace(new StackTraceElement[] {source("accept", SECRET + ".java")});
        sql.setStackTrace(new StackTraceElement[0]);
        detail.setStackTrace(
                new StackTraceElement[] {
                    source(SECRET, SECRET + ".java"), source("lock", SECRET + ".java")
                });
        var data = FailureDiagnostics.describe(wrapper);
        assertEquals(IllegalStateException.class.getName(), data.get("error.exception_class"));
        assertEquals(MessageForbiddenSql.class.getName(), data.get("error.root_class"));
        assertEquals("40001", data.get("error.sql_state"));
        assertEquals("1213", data.get("error.sql_vendor_code"));
        assertEquals(
                "org.streamagent.infrastructure.persistence.DurableStore#lock:123",
                data.get("error.source"));
        assertFalse(data.toString().contains(SECRET));
        assertThrows(UnsupportedOperationException.class, () -> data.put("unsafe", SECRET));
    }

    @Test
    void rejectsUntrustedSymbolsAndMalformedSqlStateAndBoundsCyclesAndLongChains() {
        var sql = new MessageForbiddenSql(SECRET + "\n", 1064);
        sql.setStackTrace(
                new StackTraceElement[] {
                    source(SECRET, "secret.java"),
                    new StackTraceElement("org.streamagent.Unknown" + SECRET, "execute", SECRET, 1)
                });
        var peer = new SQLException(SECRET, "42000", 1054);
        peer.setStackTrace(new StackTraceElement[0]);
        sql.initCause(peer);
        peer.initCause(sql);
        sql.setNextException(peer);
        peer.setNextException(sql);
        var cycle = assertTimeout(Duration.ofSeconds(1), () -> FailureDiagnostics.describe(sql));
        assertFalse(cycle.containsKey("error.source"));
        assertFalse(cycle.toString().contains(SECRET));
        var malformed = FailureDiagnostics.describe(new MessageForbiddenSql(SECRET, 1064));
        assertFalse(malformed.containsKey("error.sql_state"));

        var root = new IllegalStateException(SECRET);
        Throwable cursor = root;
        for (int i = 0; i < 100; i++) {
            var next = new IllegalStateException(SECRET);
            cursor.initCause(next);
            cursor = next;
        }
        var bounded = assertTimeout(Duration.ofSeconds(1), () -> FailureDiagnostics.describe(root));
        assertEquals("true", bounded.get("error.diagnostics_truncated"));
        assertTrue(bounded.toString().length() < 1000);
        assertFalse(bounded.toString().contains(SECRET));
        var broken =
                new RuntimeException(SECRET) {
                    @Override
                    public synchronized Throwable getCause() {
                        throw new IllegalStateException(SECRET);
                    }
                };
        var fallback = FailureDiagnostics.describe(broken);
        assertEquals("true", fallback.get("error.diagnostics_unavailable"));
        assertFalse(fallback.toString().contains(SECRET));
    }

    @Test
    void telemetryLogsAndSpanTagsContainOnlyStructuralDiagnostics() {
        var tracer = mock(Tracer.class);
        var builder = mock(Span.Builder.class);
        var span = mock(Span.class);
        var context = mock(TraceContext.class);
        when(tracer.spanBuilder()).thenReturn(builder);
        when(builder.name(anyString())).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(() -> {});
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("1".repeat(32));
        when(context.spanId()).thenReturn("2".repeat(16));
        when(context.sampled()).thenReturn(true);
        var logger = (Logger) LoggerFactory.getLogger(ExecutionTelemetry.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        var meters = new SimpleMeterRegistry();
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.WARN);
        try {
            var telemetry = new ExecutionTelemetry(tracer, meters);
            var cause = new MessageForbiddenSql("40001", 1213);
            cause.setStackTrace(new StackTraceElement[] {source("accept", SECRET + ".java")});
            try (var scope = telemetry.open("agent.run", "", Map.of("run.id", "safe-run"))) {
                scope.error("execution_failed", new IllegalStateException(SECRET, cause));
            }
            verify(span).tag("error.type", "execution_failed");
            verify(span).tag("error.sql_state", "40001");
            verify(span).tag("error.sql_vendor_code", "1213");
            verify(span)
                    .tag(
                            "error.source",
                            "org.streamagent.infrastructure.persistence.DurableStore#accept:123");
            verify(span, never()).error(any(Throwable.class));
            verify(span).end();
            var tags = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(span, atLeastOnce()).tag(anyString(), tags.capture());
            assertTrue(tags.getAllValues().stream().noneMatch(value -> value.contains(SECRET)));
            assertEquals(1, appender.list.size());
            var event = appender.list.getFirst();
            assertEquals(ch.qos.logback.classic.Level.WARN, event.getLevel());
            assertNull(event.getThrowableProxy());
            assertFalse(event.getFormattedMessage().contains(SECRET));
            assertTrue(event.getFormattedMessage().contains("error.sql_state=40001"));
            assertTrue(event.getFormattedMessage().contains("error.sql_vendor_code=1213"));
        } finally {
            logger.setLevel(previousLevel);
            logger.detachAppender(appender);
            appender.stop();
            meters.close();
        }
    }
}
