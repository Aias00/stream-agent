package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.*;
import io.micrometer.tracing.*;

import org.slf4j.*;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Bounded metric dimensions; IDs belong only in spans and logs. Never records prompts or
 * credentials.
 */
@Component
public class ExecutionTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionTelemetry.class);
    private final Tracer tracer;
    private final MeterRegistry meters;
    private static final ThreadLocal<Map<String, String>> CORRELATION = new ThreadLocal<>();

    /** Immutable task metadata; explicitly captured by reactive model contexts. */
    public static Map<String, String> correlation() {
        var value = CORRELATION.get();
        return value == null ? Map.of() : value;
    }

    public static MetadataScope withCorrelation(Map<String, String> attributes) {
        return new MetadataScope(attributes);
    }

    public static final class MetadataScope implements AutoCloseable {
        private final Map<String, String> previous = CORRELATION.get();
        private boolean closed;

        private MetadataScope(Map<String, String> attributes) {
            CORRELATION.set(Map.copyOf(attributes));
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (previous == null) CORRELATION.remove();
            else CORRELATION.set(previous);
        }
    }

    private static Map<String, String> correlated(Map<String, String> attributes) {
        var result = new java.util.HashMap<>(correlation());
        result.putAll(attributes);
        return result;
    }

    public ExecutionTelemetry(Tracer tracer, MeterRegistry meters) {
        this.tracer = tracer;
        this.meters = meters;
    }

    public Scope open(String operation, String parent, Map<String, String> attributes) {
        var merged = correlated(attributes);
        // Langfuse v4 events_only renders observation names, not legacy trace.name.
        String display =
                operation.equals("agent.run")
                        ? merged.getOrDefault("langfuse.trace.name", operation)
                        : operation;
        var builder = tracer.spanBuilder().name(display);
        if (!display.equals(operation)) builder.tag("agent.operation.name", operation);
        if (validParent(parent)) {
            var parts = parent.split("-");
            builder.setParent(
                    tracer.traceContextBuilder()
                            .traceId(parts[1])
                            .spanId(parts[2])
                            .sampled((Integer.parseInt(parts[3], 16) & 1) == 1)
                            .build());
        }
        merged.forEach(builder::tag);
        return new Scope(operation, builder.start(), true, merged, System.currentTimeMillis());
    }

    public Scope detached(String operation, String parent, Map<String, String> attributes) {
        return detachedAt(operation, parent, attributes, System.currentTimeMillis());
    }

    public Scope detachedAt(
            String operation, String parent, Map<String, String> attributes, long startedAt) {
        var builder = tracer.spanBuilder().name(operation);
        if (validParent(parent)) {
            var parts = parent.split("-");
            builder.setParent(
                    tracer.traceContextBuilder()
                            .traceId(parts[1])
                            .spanId(parts[2])
                            .sampled((Integer.parseInt(parts[3], 16) & 1) == 1)
                            .build());
        }
        var merged = correlated(attributes);
        merged.forEach(builder::tag);
        builder.startTimestamp(startedAt, TimeUnit.MILLISECONDS);
        return new Scope(operation, builder.start(), false, merged, startedAt);
    }

    public static boolean validParent(String value) {
        return value != null
                && value.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
                && !value.substring(3, 35).equals("0".repeat(32))
                && !value.substring(36, 52).equals("0".repeat(16));
    }

    public String context() {
        return context(tracer.currentSpan());
    }

    private String context(Span span) {
        if (span == null) return "";
        var c = span.context();
        return "00-"
                + c.traceId()
                + "-"
                + c.spanId()
                + "-"
                + (Boolean.TRUE.equals(c.sampled()) ? "01" : "00");
    }

    public enum ModelResponseStage {
        HEADERS,
        FIRST_FRAME,
        FIRST_TEXT
    }

    public enum ModelGenerationOutcome {
        SUCCESS,
        ERROR,
        CANCELLED
    }

    public void modelGeneration(ModelGenerationOutcome outcome, long elapsedNanos) {
        Timer.builder("agent.model.generation.duration")
                .tag("outcome", outcome.name().toLowerCase(java.util.Locale.ROOT))
                .description(
                        "Provider stream interval from first nonempty content to terminal signal;"
                                + " includes final usage frames, excludes pre-content wait")
                .minimumExpectedValue(java.time.Duration.ofMillis(1))
                .maximumExpectedValue(java.time.Duration.ofMinutes(5))
                .publishPercentileHistogram()
                .register(meters)
                .record(Math.max(0, elapsedNanos), TimeUnit.NANOSECONDS);
    }

    public void modelResponse(ModelResponseStage stage, long elapsedNanos) {
        Timer.builder("agent.model.response.latency")
                .tag("stage", stage.name().toLowerCase(java.util.Locale.ROOT))
                .description(
                        "Provider response boundaries from request start; first_frame is a complete"
                                + " SSE frame")
                .minimumExpectedValue(java.time.Duration.ofMillis(1))
                .maximumExpectedValue(java.time.Duration.ofSeconds(90))
                .publishPercentileHistogram()
                .register(meters)
                .record(Math.max(0, elapsedNanos), TimeUnit.NANOSECONDS);
    }

    public void event(String type, String outcome) {
        meters.counter("agent.operations", "operation", type, "outcome", outcome).increment();
    }

    public void gauge(String name, java.util.function.ToDoubleFunction<Object> read, Object state) {
        Gauge.builder(name, state, read).register(meters);
    }

    public final class Scope implements AutoCloseable {
        private final String operation;
        private final Span span;
        private final Tracer.SpanInScope scope;
        private final Map<String, String> attributes;
        private final long started;
        private final long startedAtMillis;
        private String outcome = "success";
        private Map<String, String> errorDetails = Map.of();
        private boolean ended;

        Scope(
                String operation,
                Span span,
                boolean attach,
                Map<String, String> attributes,
                long startedAt) {
            this.startedAtMillis = startedAt;
            this.started =
                    System.nanoTime()
                            - TimeUnit.MILLISECONDS.toNanos(
                                    Math.max(0, System.currentTimeMillis() - startedAt));
            this.operation = operation;
            this.span = span;
            this.attributes = new java.util.HashMap<>(attributes);
            this.scope = attach ? tracer.withSpan(span) : () -> {};
        }

        public String parent() {
            return context(span);
        }

        public String traceId() {
            return span.context().traceId();
        }

        public synchronized void tag(String name, String value) {
            if (ended) return;
            span.tag(name, value);
            attributes.put(name, value);
        }

        public synchronized void error(String category) {
            if (ended) return;
            outcome = "error";
            span.tag("error.type", category);
            span.tag("langfuse.observation.level", "ERROR");
        }

        public synchronized void error(String category, Throwable failure) {
            if (ended) return;
            error(category);
            errorDetails = FailureDiagnostics.describe(failure);
            errorDetails.forEach(span::tag);
        }

        public synchronized void cancelled() {
            if (ended || outcome.equals("error")) return;
            outcome = "cancelled";
            span.tag("langfuse.observation.level", "WARNING");
        }

        @Override
        public synchronized void close() {
            finish(null);
        }

        /** Closed historical intervals (e.g. DB queue time) must not include observer delay. */
        public synchronized void closeAt(long finishedAt) {
            finish(Math.max(startedAtMillis, finishedAt));
        }

        private void finish(Long finishedAt) {
            if (ended) return;
            ended = true;
            long elapsed =
                    finishedAt == null
                            ? Math.max(0, System.nanoTime() - started)
                            : TimeUnit.MILLISECONDS.toNanos(finishedAt - startedAtMillis);
            try {
                span.tag("outcome", outcome);
                Timer.builder("agent.operation.duration")
                        .tags("operation", operation, "outcome", outcome)
                        .minimumExpectedValue(java.time.Duration.ofMillis(1))
                        .maximumExpectedValue(java.time.Duration.ofMinutes(5))
                        .publishPercentileHistogram()
                        .register(meters)
                        .record(elapsed, TimeUnit.NANOSECONDS);
                event(operation, outcome);
                var entry = outcome.equals("error") ? LOG.atWarn() : LOG.atInfo();
                entry.log(
                        "operation={} outcome={} trace_id={} span_id={} duration_ms={} run_id={}"
                                + " session_id={} error_detail={}",
                        operation,
                        outcome,
                        span.context().traceId(),
                        span.context().spanId(),
                        TimeUnit.NANOSECONDS.toMillis(elapsed),
                        attributes.getOrDefault("run.id", ""),
                        attributes.getOrDefault("session.id", ""),
                        errorDetails);
            } finally {
                try {
                    scope.close();
                } finally {
                    if (finishedAt == null) span.end();
                    else span.end(finishedAt, TimeUnit.MILLISECONDS);
                }
            }
        }
    }
}
