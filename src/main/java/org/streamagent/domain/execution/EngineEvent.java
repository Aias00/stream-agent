package org.streamagent.domain.execution;

/**
 * Internal execution SPI events. Worker selects durable public output; hidden reasoning is
 * excluded.
 */
public sealed interface EngineEvent {
    record ToolRequested(
            String id,
            String name,
            String arguments,
            int ordinal,
            java.util.concurrent.CompletableFuture<String> reply)
            implements EngineEvent {
        @Override
        public String toString() {
            return "EngineEvent.ToolRequested[" + name + ",redacted]";
        }
    }

    /** Startup handshake completed; never forwarded as user-visible content. */
    record Ready() implements EngineEvent {}

    /** Engine-reported attempts are observations, not authoritative proxy metering. */
    record ModelStarted(int attempt, String purpose) implements EngineEvent {
        public ModelStarted {
            if (attempt < 1 || !("chat".equals(purpose) || "compaction".equals(purpose)))
                throw new IllegalArgumentException("invalid engine model attempt");
        }
    }

    record ModelCompleted(
            int attempt, String purpose, Long input, Long output, Long cacheRead, Long cacheWrite)
            implements EngineEvent {
        public ModelCompleted {
            new ModelStarted(attempt, purpose);
            for (Long value : new Long[] {input, output, cacheRead, cacheWrite})
                if (value != null && value < 0)
                    throw new IllegalArgumentException("invalid engine usage");
        }
    }

    record TextDelta(String text) implements EngineEvent {
        public TextDelta {
            if (text == null || text.length() > 8192)
                throw new IllegalArgumentException("invalid engine delta");
        }
    }

    /** Authoritative last assistant message; previews are never used as the final result. */
    record AssistantCompleted(String text) implements EngineEvent {
        public AssistantCompleted {
            if (text == null || text.isBlank() || text.length() > 65536)
                throw new IllegalArgumentException("invalid engine answer");
        }
    }

    record Settled(boolean aborted) implements EngineEvent {}

    record Failed(Code code) implements EngineEvent {
        public Failed {
            java.util.Objects.requireNonNull(code);
        }
    }

    enum Code {
        STARTUP,
        EXITED,
        OOM,
        PROTOCOL,
        BACKPRESSURE,
        EXTENSION,
        DEADLINE,
        STOP_FAILED
    }

    final class Failure extends RuntimeException {
        private final Code code;

        public Failure(Code code) {
            super("execution engine failed: " + code);
            this.code = java.util.Objects.requireNonNull(code);
        }

        public static Failure find(Throwable error) {
            var seen =
                    java.util.Collections.newSetFromMap(
                            new java.util.IdentityHashMap<Throwable, Boolean>());
            for (int i = 0;
                    error != null && i < 32 && seen.add(error);
                    i++, error = error.getCause())
                if (error instanceof Failure failure) return failure;
            return null;
        }

        public String publicCode() {
            return "EXECUTION_ENGINE_" + code.name();
        }

        public Code code() {
            return code;
        }
    }
}
