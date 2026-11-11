package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;

import java.util.List;
import java.util.function.Supplier;

/**
 * Trusted deployment SPI. Processors cannot grant permissions, change durable task state, or own
 * retries.
 *
 * <p>Instances are shared across concurrent runs, sessions and applications. Every method,
 * including validation, must be thread-safe. Keep execution state in invocation-local variables;
 * never store the current user, context, messages, counters or cancellation handle in a processor
 * field. Configuration and metadata are read-only; validation must not alter a later invocation.
 *
 * <p>Reactive callbacks may run off the owning Worker thread. Capture the supplied ExecutionContext
 * explicitly; do not recover identity from Worker ThreadLocals in callbacks. Allocate mutable
 * stream state inside Flux.defer (per subscription), preserve demand and cancellation, and release
 * resources on completion, error and cancellation. Do not leave detached background work after the
 * scope ends. Deployment allowlisting is a trust boundary, not a sandbox or proof of a plugin's
 * thread safety.
 */
public interface LifecycleProcessor {
    record Descriptor(String id, String version, ProcessorPlan.Kind kind) {
        public Descriptor {
            if (kind == null
                    || id == null
                    || !id.matches("[a-z][a-z0-9_.-]{0,63}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}"))
                throw new IllegalArgumentException("invalid processor descriptor");
        }

        public String key() {
            return id + "@" + version;
        }
    }

    Descriptor descriptor();

    /**
     * Static operator-facing metadata only; never include credentials or deployment endpoint
     * values.
     */
    default String description() {
        return "";
    }

    /** Optional JSON Schema for config editors. Validation remains authoritative on the server. */
    default JsonNode configSchema() {
        return null;
    }

    void validate(JsonNode config);

    /** Optional pure compatibility check against the published result/tool/runtime contract. */
    default void validatePublication(JsonNode config, ProcessorPublication publication) {}

    /**
     * Contributions are untrusted reference data; the host owns ordering, budgeting and provenance.
     */
    interface ContextContributor extends LifecycleProcessor {
        List<String> contribute(ExecutionContext context, JsonNode config);
    }

    /**
     * Wraps exactly one host-owned model request; subscription/retry ownership remains with the
     * host. Do not cache/share/replay the returned Flux between calls or retain {@code next}; its
     * request and cancellation belong to this execution only. Invoke {@code next} once and
     * subscribe once.
     */
    interface ModelWrapper extends LifecycleProcessor {
        Flux<Models.ChatChunk> wrap(
                ExecutionContext context, JsonNode config, Supplier<Flux<Models.ChatChunk>> next);
    }

    /**
     * A veto only. Passing cannot override authorization, schema, quotas or the execution fence.
     */
    interface ToolPolicy extends LifecycleProcessor {
        void beforeTool(ExecutionContext context, JsonNode config, String tool, boolean writes);
    }

    /**
     * A veto only. The existing public result schema and fenced completion still run afterwards.
     */
    interface ResultAcceptance extends LifecycleProcessor {
        void accept(ExecutionContext context, JsonNode config, String result);
    }
}
