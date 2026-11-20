package org.streamagent.worker.engine;

import org.streamagent.domain.execution.ExecutionContext;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/** Deployment-owned launch seam; no application-selected executable or fallback. */
@FunctionalInterface
public interface PiProcessTransport {
    Handle start(
            ProcessBuilder nativeCommand,
            Path directory,
            String model,
            RunModelProxy.Grant grant,
            EngineToolServer tools,
            Set<String> allowedTools,
            ExecutionContext context)
            throws IOException;

    interface Handle extends AutoCloseable {
        Process process();

        default String executionId() {
            return "unavailable";
        }

        /** Implementations with independent deadline cleanup invoke this before destruction. */
        default void beforeClose(Runnable capture) {}

        /** Unconfirmed causes remain generic; callers must never infer OOM from exit 137. */
        default org.streamagent.domain.execution.EngineEvent.Code exitFailure() {
            return org.streamagent.domain.execution.EngineEvent.Code.EXITED;
        }

        /** True only when the physical runtime is confirmed stopped. */
        boolean stop();

        @Override
        void close();
    }
}
