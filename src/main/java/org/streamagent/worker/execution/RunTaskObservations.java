package org.streamagent.worker.execution;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

/** Best-effort observations around caller-owned persistence; never converts failure to success. */
final class RunTaskObservations {
    private RunTaskObservations() {}
    record Persistence(TaskTelemetry.CompletionState state, boolean rejected) {}
    static TaskTelemetry.Observation start(TaskTelemetry telemetry, TaskTelemetry.Link link, String op) {
        if (telemetry == null || link == null) return null;
        try { return telemetry.start(op, link); } catch (RuntimeException ignored) { return null; }
    }
    static void observationError(TaskTelemetry.Observation observation, Throwable failure) {
        if (observation != null)
            try {
                if (failure instanceof CancellationException) observation.cancelled();
                else observation.error(failure);
            } catch (RuntimeException ignored) {
            }
    }

    static void observationTag(
            TaskTelemetry.Observation observation, String name, String value) {
        if (observation != null)
            try {
                observation.tag(name, value);
            } catch (RuntimeException ignored) {
            }
    }

    static void observationClose(TaskTelemetry.Observation observation) {
        if (observation != null)
            try {
                observation.close();
            } catch (RuntimeException ignored) {
            }
    }

    static Persistence persist(TaskTelemetry taskTelemetry, DurableStore.Run run, TaskTelemetry.Link link, String operation, Runnable action) {
        var observation = start(taskTelemetry, link, operation);
        boolean rejected = false;
        try {
            action.run();
            TaskTelemetry.CompletionState state = null;
            if (taskTelemetry != null)
                try {
                    state = taskTelemetry.completionState(run.id(), run.epoch());
                } catch (RuntimeException ignored) {
                }
            if (state == null) observationTag(observation, "task.persistence.applied", "unknown");
            else {
                observationTag(observation, "task.run_status", state.runStatus());
                observationTag(
                        observation,
                        "execution.epoch_matches",
                        Boolean.toString(state.epochMatches()));
                boolean applied =
                        state.epochMatches()
                                && Objects.equals(
                                        state.runStatus(),
                                        operation.equals("agent.task.complete")
                                                ? "COMPLETED"
                                                : "FAILED");
                observationTag(observation, "task.persistence.applied", Boolean.toString(applied));
                if (state.resultValidation() != null && !state.resultValidation().isEmpty())
                    observationTag(observation, "result.validation", state.resultValidation());
                if (!applied) {
                    rejected = true;
                    if (observation != null)
                        try {
                            observation.cancelled();
                        } catch (RuntimeException ignored) {
                        }
                } else if ("INVALID".equals(state.resultValidation()))
                    observationError(
                            observation, new IllegalStateException("result validation failed"));
            }
            return new Persistence(state, rejected);
        } catch (RuntimeException | Error failure) {
            observationError(observation, failure);
            throw failure;
        } finally {
            observationClose(observation);
        }
    }

}
