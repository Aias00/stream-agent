package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.streamagent.domain.model.AiContentSanitizer;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Per-provider-request telemetry. Never changes execution outcomes or uses content as metric
 * labels.
 */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class ModelObservations {
    public record Context(
            String runId,
            String sessionId,
            long epoch,
            String parent,
            String agentId,
            long agentRevision,
            org.streamagent.infrastructure.observability.FirstOutputTelemetry.Tracker firstOutput,
            Map<String, String> correlation) {
        public Context {
            correlation = correlation == null ? Map.of() : Map.copyOf(correlation);
        }

        public Context(
                String runId,
                String sessionId,
                long epoch,
                String parent,
                String agentId,
                long agentRevision,
                org.streamagent.infrastructure.observability.FirstOutputTelemetry.Tracker
                        firstOutput) {
            this(
                    runId,
                    sessionId,
                    epoch,
                    parent,
                    agentId,
                    agentRevision,
                    firstOutput,
                    ExecutionTelemetry.correlation());
        }

        public Context(
                String runId,
                String sessionId,
                long epoch,
                String parent,
                String agentId,
                long agentRevision) {
            this(runId, sessionId, epoch, parent, agentId, agentRevision, null);
        }

        public Context(String runId, String sessionId, long epoch, String parent) {
            this(runId, sessionId, epoch, parent, "", 0);
        }
    }

    private final ExecutionTelemetry telemetry;
    private final ObjectMapper json;
    private final String contentMode;
    private final int contentLimit;
    private final AiContentSanitizer sanitizer;

    public ModelObservations(
            ExecutionTelemetry telemetry,
            ObjectMapper json,
            @Value("${agent.observability.ai.content-mode:off}") String contentMode,
            @Value("${agent.observability.ai.max-content-characters:2000}") int contentLimit,
            ObjectProvider<AiContentSanitizer> sanitizers) {
        if (!Set.of("off", "redacted").contains(contentMode)
                || contentLimit < 256
                || contentLimit > 16000)
            throw new IllegalArgumentException("invalid AI observability content settings");
        this.telemetry = telemetry;
        this.json = json;
        this.contentMode = contentMode;
        this.contentLimit = contentLimit;
        sanitizer = sanitizers.getIfAvailable();
        if (contentMode.equals("redacted") && sanitizer == null)
            throw new IllegalArgumentException(
                    "redacted AI telemetry requires an AiContentSanitizer bean");
    }

    public static Context context(DurableStore.Run run, String parent) {
        return context(run, parent, null);
    }

    public static Context context(
            DurableStore.Run run,
            String parent,
            org.streamagent.infrastructure.observability.FirstOutputTelemetry.Tracker firstOutput) {
        var policy = org.streamagent.domain.admin.AgentConfiguration.current();
        return new Context(
                run.id(),
                run.sessionId(),
                run.epoch(),
                parent,
                policy == null ? "" : policy.id(),
                policy == null ? 0 : policy.revision(),
                firstOutput);
    }

    Context capture() {
        var run = ModelBudget.currentRun();
        return run == null
                ? new Context("", "", 0, telemetry.context())
                : context(run, telemetry.context());
    }

    public Generation start(
            Context context,
            String operation,
            String model,
            String provider,
            Object input,
            Map<String, Object> parameters) {
        ExecutionTelemetry.Scope span = null;
        try {
            // Reactive model callbacks do not inherit the worker ThreadLocal. The context owns
            // an immutable snapshot so concurrent runs cannot overwrite each other's identity.
            var attributes = new HashMap<String, String>(context.correlation());
            attributes.put("langfuse.observation.type", "generation");
            attributes.put("gen_ai.operation.name", operation);
            attributes.put("gen_ai.request.model", model);
            attributes.put("langfuse.observation.model.name", model);
            attributes.put("gen_ai.provider.name", provider);
            if (!context.runId().isEmpty()) attributes.put("run.id", context.runId());
            if (!context.sessionId().isEmpty()) attributes.put("session.id", context.sessionId());
            attributes.put("execution.epoch", String.valueOf(context.epoch()));
            attributes.put("langfuse.observation.metadata.run_id", context.runId());
            attributes.put(
                    "langfuse.observation.metadata.execution_epoch",
                    String.valueOf(context.epoch()));
            if (!context.agentId().isEmpty()) {
                attributes.put("langfuse.observation.metadata.agent_id", context.agentId());
                attributes.put(
                        "langfuse.observation.metadata.agent_revision",
                        String.valueOf(context.agentRevision()));
            }
            attributes.put(
                    "langfuse.observation.model.parameters", json.writeValueAsString(parameters));
            attributes.put("langfuse.observation.metadata.content_mode", contentMode);
            if (contentMode.equals("off"))
                attributes.put(
                        "langfuse.observation.metadata.content_omitted_reason", "capture_disabled");
            span = telemetry.detached("agent.model.request", context.parent(), attributes);
        } catch (Exception ignored) {
            /* Export failures must not prevent a model request. */
        }
        var generation =
                new Generation(
                        span,
                        "chat".equals(operation) && context.firstOutput() != null
                                ? context.firstOutput().request()
                                : null);
        generation.content("input", input);
        return generation;
    }

    public final class Generation {
        private final ExecutionTelemetry.Scope span;
        private final org.streamagent.infrastructure.observability.FirstOutputTelemetry.Request
                firstOutput;
        private final StringBuilder output = new StringBuilder();
        private final long startedNanos = System.nanoTime();
        private long firstTextNanos = -1;
        private final EnumSet<ExecutionTelemetry.ModelResponseStage> boundaries =
                EnumSet.noneOf(ExecutionTelemetry.ModelResponseStage.class);
        private boolean first, ended, failed, completed;

        private void boundary(ExecutionTelemetry.ModelResponseStage stage) {
            if (ended || !boundaries.add(stage)) return;
            long elapsed = Math.max(0, System.nanoTime() - startedNanos);
            String name = stage.name().toLowerCase(java.util.Locale.ROOT);
            tag(
                    "langfuse.observation.metadata.response_" + name + "_ms",
                    Double.toString(elapsed / 1_000_000.0));
            try {
                telemetry.modelResponse(stage, elapsed);
            } catch (RuntimeException ignored) {
            }
        }

        public synchronized void headers() {
            boundary(ExecutionTelemetry.ModelResponseStage.HEADERS);
        }

        public synchronized void frame() {
            boundary(ExecutionTelemetry.ModelResponseStage.FIRST_FRAME);
        }

        Generation(
                ExecutionTelemetry.Scope span,
                org.streamagent.infrastructure.observability.FirstOutputTelemetry.Request
                        firstOutput) {
            this.span = span;
            this.firstOutput = firstOutput;
        }

        private void tag(String key, String value) {
            try {
                if (span != null) span.tag(key, value);
            } catch (RuntimeException ignored) {
            }
        }

        void content(String direction, Object value) {
            if (!contentMode.equals("redacted") || span == null || value == null) return;
            try {
                String raw = value instanceof String text ? text : json.writeValueAsString(value);
                String sanitized = sanitizer.sanitize(direction, raw);
                if (sanitized == null) {
                    tag("ai.content." + direction + ".omitted", "sanitizer_declined");
                    return;
                }
                boolean truncated = sanitized.length() > contentLimit;
                int end = Math.min(sanitized.length(), contentLimit);
                if (end > 0
                        && end < sanitized.length()
                        && Character.isHighSurrogate(sanitized.charAt(end - 1))) end--;
                tag("langfuse.observation." + direction, sanitized.substring(0, end));
                if (truncated) tag("ai.content." + direction + ".truncated", "true");
            } catch (Exception ignored) {
                tag("ai.content." + direction + ".omitted", "sanitizer_failed");
            }
        }

        public synchronized void chunk(String text) {
            if (ended || text.isEmpty()) return;
            boundary(ExecutionTelemetry.ModelResponseStage.FIRST_TEXT);
            if (firstTextNanos < 0) firstTextNanos = System.nanoTime();
            if (firstOutput != null) firstOutput.text();
            first();
            // Bound raw accumulation; discard the whole content if it overflows, rather than redact
            // a partial secret.
            if (contentMode.equals("redacted") && !overflow) {
                if (output.length() + text.length() > 16000) {
                    output.setLength(0);
                    overflow = true;
                } else output.append(text);
            }
        }

        private boolean overflow;

        public synchronized void first() {
            if (!ended && !first) {
                first = true;
                tag(
                        "langfuse.observation.completion_start_time",
                        java.time.Instant.now().toString());
            }
        }

        public synchronized void usage(JsonNode usage) {
            if (ended
                    || !usage.path("prompt_tokens").isIntegralNumber()
                    || !usage.path("completion_tokens").isIntegralNumber()
                    || !usage.path("prompt_tokens").canConvertToLong()
                    || !usage.path("completion_tokens").canConvertToLong()) return;
            long input = usage.path("prompt_tokens").asLong(),
                    out = usage.path("completion_tokens").asLong();
            if (input < 0 || out < 0) return;
            tag(
                    "langfuse.observation.usage_details",
                    "{\"input\":" + input + ",\"output\":" + out + "}");
        }

        public synchronized void error(Throwable failure) {
            if (ended) return;
            failed = true;
            tag("langfuse.observation.level", "ERROR");
            tag("langfuse.observation.status_message", "Model request failed");
            try {
                if (span != null) span.error("model_failed", failure);
            } catch (RuntimeException ignored) {
            }
        }

        /**
         * Protocol completion precedes downstream cleanup, which may reentrantly dispose the
         * subscription.
         */
        public synchronized void completed() {
            if (!ended && !failed) completed = true;
        }

        public synchronized void end(reactor.core.publisher.SignalType signal) {
            if (ended) return;
            // One provider request only: tool execution between requests is excluded.
            tag(
                    "langfuse.observation.metadata.provider_request_duration_ms",
                    Double.toString(Math.max(0, System.nanoTime() - startedNanos) / 1_000_000.0));
            if (firstTextNanos >= 0) {
                long elapsed = Math.max(0, System.nanoTime() - firstTextNanos);
                var outcome =
                        failed || signal == reactor.core.publisher.SignalType.ON_ERROR
                                ? ExecutionTelemetry.ModelGenerationOutcome.ERROR
                                : signal == reactor.core.publisher.SignalType.CANCEL && !completed
                                        ? ExecutionTelemetry.ModelGenerationOutcome.CANCELLED
                                        : ExecutionTelemetry.ModelGenerationOutcome.SUCCESS;
                tag(
                        "langfuse.observation.metadata.generation_after_first_text_ms",
                        Double.toString(elapsed / 1_000_000.0));
                try {
                    telemetry.modelGeneration(outcome, elapsed);
                } catch (RuntimeException ignored) {
                }
            }
            if (overflow) tag("ai.content.output.omitted", "size_limit");
            else if (!output.isEmpty()) content("output", output.toString());
            if (signal == reactor.core.publisher.SignalType.CANCEL && !failed && !completed) {
                tag("langfuse.observation.level", "WARNING");
                tag("langfuse.observation.status_message", "Model request cancelled");
                try {
                    if (span != null) span.cancelled();
                } catch (RuntimeException ignored) {
                }
            }
            ended = true;
            try {
                if (span != null) span.close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
