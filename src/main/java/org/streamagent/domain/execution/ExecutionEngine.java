package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

/**
 * Trusted, thread-safe deployment SPI. All mutable execution state belongs to one EngineRun. The
 * engine cannot acknowledge a task, write authoritative state or acquire additional tools. Adapters
 * must isolate processes and must not inherit host credentials or arbitrary environment.
 */
public interface ExecutionEngine {
    AgentRuntime.Descriptor descriptor();

    default Set<ProcessorPlan.Kind> supportedProcessorKinds() {
        return Set.of();
    }

    /** Pure configuration validation. No process, network or model may be started here. */
    void validate(JsonNode config);

    default void validateTools(Set<String> names) {
        if (!names.isEmpty()) throw new ExecutionCapabilities.Unavailable();
    }

    /**
     * Deployment proof that repeating a model request cannot perform an unledgered business action.
     */
    default boolean supportsModelOnlyReplay() {
        return false;
    }

    EngineRun start(StartSpec spec, ExecutionContext context);

    record StartSpec(
            ExecutionEngineSelection engine,
            ExecutionSelection.ModelBinding model,
            List<Models.Message> inputs,
            Set<String> allowedTools,
            EngineToolCalls tools) {
        public StartSpec(
                ExecutionEngineSelection engine,
                ExecutionSelection.ModelBinding model,
                List<Models.Message> inputs,
                Set<String> allowedTools) {
            this(engine, model, inputs, allowedTools, null);
        }

        public StartSpec {
            java.util.Objects.requireNonNull(engine);
            inputs = List.copyOf(inputs);
            allowedTools = Set.copyOf(allowedTools);
            if (tools != null && !tools.definitions().keySet().equals(allowedTools))
                throw new IllegalArgumentException("engine tool snapshot mismatch");
        }
    }

    enum CancelReason {
        CANCELLED,
        DEADLINE,
        FENCED,
        FAILURE,
        BACKPRESSURE
    }

    enum CancelStage {
        ABORT,
        CLOSE_INPUT,
        TERMINATE,
        KILL
    }

    interface EngineRun {
        /** Best-effort, bounded metadata capture before shutdown; never changes the task result. */
        default void captureDiagnostics(String outcome, String branch) {}

        /** Exactly one subscription; the producer must release resources when cancelled. */
        Flux<EngineEvent> events();

        /** True means execution has stopped, not merely that an abort was received. */
        Mono<Boolean> stop(CancelReason reason, CancelStage stage);
    }
}
