package org.streamagent.domain.execution;

import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Set;

/** Agent dialogue only. The worker retains leases, fencing, budgets and durable output. */
public interface AgentRuntime {
    record Capabilities(
            boolean streaming,
            boolean cancellation,
            @com.fasterxml.jackson.annotation.JsonProperty("structured_result")
                    boolean structuredResult,
            @com.fasterxml.jackson.annotation.JsonProperty("tool_calling") boolean toolCalling,
            boolean interaction,
            boolean checkpoint,
            boolean handoff) {}

    record Descriptor(String id, String version, Set<String> features, Capabilities capabilities) {
        public Descriptor {
            features = Set.copyOf(features);
            java.util.Objects.requireNonNull(capabilities);
        }

        public Descriptor(String id, String version, Set<String> features) {
            this(
                    id,
                    version,
                    features,
                    new Capabilities(
                            features.contains("streaming"),
                            features.contains("cancellation"),
                            features.contains("structured_result"),
                            features.contains("tool_calling"),
                            features.contains("interaction"),
                            features.contains("checkpoint"),
                            features.contains("handoff")));
        }
    }

    Descriptor NATIVE_DESCRIPTOR =
            new Descriptor(
                    "native",
                    "1",
                    Set.of("structured_result", "tool_calling"),
                    new Capabilities(true, true, true, true, false, false, false));

    enum FinalTextMode {
        ALL_TURNS,
        LAST_TURN
    }

    Descriptor descriptor();

    /**
     * Runtime-owned hooks must be explicitly supported. The Worker always owns context/result
     * hooks.
     */
    default Set<ProcessorPlan.Kind> supportedProcessorKinds() {
        return Set.of();
    }

    static boolean supportsProcessorPlan(AgentRuntime runtime, ProcessorPlan plan) {
        if (runtime == null) return false;
        if (plan == null) return true;
        var declared = runtime.supportedProcessorKinds();
        return plan.bindings().stream()
                .allMatch(
                        binding ->
                                binding.kind() == ProcessorPlan.Kind.CONTEXT
                                        || binding.kind() == ProcessorPlan.Kind.RESULT
                                        || declared != null && declared.contains(binding.kind()));
    }

    /**
     * Published v1/v2 definitions currently select native@1 implicitly; no alternate engine is
     * frozen.
     */
    static boolean supportsNativeProtocol(AgentRuntime runtime, boolean requiresTools) {
        if (runtime == null) return false;
        var actual = runtime.descriptor();
        if (actual == null
                || !NATIVE_DESCRIPTOR.id().equals(actual.id())
                || !NATIVE_DESCRIPTOR.version().equals(actual.version())) return false;
        var features = actual.capabilities();
        return features != null
                && features.streaming()
                && features.cancellation()
                && features.structuredResult()
                && (!requiresTools || features.toolCalling());
    }

    /**
     * The context carries the Worker's absolute deadline and fence, without exposing persistence
     * types.
     */
    Conversation open(ExecutionContext context, List<Models.Message> messages);

    interface Conversation {
        Flux<Models.ChatChunk> next();

        /** Prepare at most one forced-final correction on the owning Worker thread. */
        default boolean recoverFinalAnswer(Throwable failure) {
            return false;
        }

        /** Retry an unobserved transport attempt without advancing a reasoning round. */
        default Flux<Models.ChatChunk> retryNext() {
            return next();
        }

        boolean continueWith(String content, List<Models.ToolCall> calls);

        FinalTextMode finalTextMode();

        /** Immutable, bounded current conversation for a tool-free result-only finalization. */
        default List<Models.Message> resultContext() {
            return List.of();
        }
    }
}
