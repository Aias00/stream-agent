package org.streamagent.domain.tools;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Shared tool metadata and invocation contracts; execution adapters belong to Worker. */
public interface ToolCatalog {
    interface Definition {
        String name();

        String description();

        JsonNode parameters();

        boolean writes();

        String version();

        List<ResourceAccess> access();
    }

    List<? extends Definition> catalog();

    /**
     * Shared deployment adapter: invocations for different runs/apps may overlap. Implementations
     * must be thread-safe and keep identity, credentials, arguments, buffers and cancellation
     * invocation-local. Treat arguments as read-only; never route a response through a shared
     * "current request" field. Check context.checkActive() before each external request and release
     * resources on every exit. A remote tool call ID is not globally unique; use the supplied run
     * identity when correlating work.
     */
    @FunctionalInterface
    public interface Invoker {
        Object invoke(Invocation context, JsonNode arguments) throws Exception;
    }

    public record Invocation(
            DurableStore.Run run,
            String callId,
            long deadlineNanos,
            String traceParent,
            String tenantId,
            String userId,
            Runnable revalidate) {
        public Invocation {
            Objects.requireNonNull(revalidate, "execution guard required");
        }

        public Invocation(
                DurableStore.Run run,
                String callId,
                long deadlineNanos,
                String traceParent,
                String tenantId,
                String userId) {
            this(run, callId, deadlineNanos, traceParent, tenantId, userId, () -> {});
        }

        public Invocation(
                DurableStore.Run run, String callId, long deadlineNanos, String traceParent) {
            this(run, callId, deadlineNanos, traceParent, "", "");
        }

        /**
         * Invoke before each external request in a multi-step adapter; ToolEngine supplies the live
         * guard.
         */
        public void checkActive() {
            if (Thread.currentThread().isInterrupted())
                throw new java.util.concurrent.CancellationException("tool interrupted");
            remainingMs();
            revalidate.run();
            remainingMs();
        }

        public long remainingMs() {
            long remaining = (deadlineNanos - System.nanoTime()) / 1_000_000;
            if (remaining < 1) throw new IllegalStateException("tool budget expired");
            return remaining;
        }
    }

    /**
     * Trusted registration metadata; target fields are read only after argument Schema validation.
     */
    public record ResourceAccess(String resource, String argument, String action) {
        public ResourceAccess {
            if (argument == null || !argument.matches("[A-Za-z0-9_]{0,64}"))
                throw new IllegalArgumentException("invalid resource argument");
            new org.streamagent.domain.security.AgentAcl.Permission(
                    resource + (argument.isEmpty() ? "" : "target"), Set.of(action));
        }

        public String resolve(JsonNode arguments) {
            if (argument.isEmpty()) return resource;
            var value = arguments.path(argument);
            if (!value.isTextual() || value.asText().isEmpty())
                throw new IllegalArgumentException("resource target is required");
            String resolved = resource + value.asText();
            new org.streamagent.domain.security.AgentAcl.Permission(resolved, Set.of(action));
            return resolved;
        }
    }
}
