package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.*;

import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.security.UserLoginSettings;

import java.util.*;

/** Fixed labels only; these are local worker observations, not global backlog counts. */
@Component
@EnabledRole("worker")
public class LoginCleanupMetrics {
    public enum Table {
        TOKENS,
        SESSIONS,
        THROTTLE,
        OIDC_FLOWS
    }

    private static final class State {
        final Counter deleted, failures;
        volatile long successAt;
        volatile int full;

        State(MeterRegistry meters, Table table) {
            String label = table.name().toLowerCase(Locale.ROOT);
            deleted =
                    Counter.builder("agent.login.cleanup.deleted")
                            .tag("table", label)
                            .register(meters);
            failures =
                    Counter.builder("agent.login.cleanup.failures")
                            .tag("table", label)
                            .register(meters);
            Gauge.builder(
                            "agent.login.cleanup.last.success",
                            this,
                            state -> state.successAt / 1000.0)
                    .tag("table", label)
                    .register(meters);
            Gauge.builder("agent.login.cleanup.batch.full", this, state -> state.full)
                    .tag("table", label)
                    .register(meters);
        }
    }

    private final Map<Table, State> states = new EnumMap<>(Table.class);

    public LoginCleanupMetrics(MeterRegistry meters, UserLoginSettings settings) {
        Gauge.builder("agent.login.cleanup.enabled", settings, value -> value.enabled() ? 1 : 0)
                .register(meters);
        for (var table : Table.values()) states.put(table, new State(meters, table));
    }

    public void success(Table table, int deleted, long at) {
        var state = states.get(table);
        state.deleted.increment(deleted);
        state.full = deleted == 1000 ? 1 : 0;
        state.successAt = at;
    }

    public void failure(Table table) {
        states.get(table).failures.increment();
    }
}
