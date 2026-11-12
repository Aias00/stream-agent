package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;

/** Read-only schedule snapshots; no run history scans or schedule state changes. */
@Component
public final class ScheduleMetrics {
    public static final int MAX_CLIENTS = 256;

    // Group in client-index order and look up only the active run by primary key. The first
    // MAX_CLIENTS clients (lexicographically) are exported; additional clients are omitted.
    // Both the result and the number of registered client labels are bounded.
    private static final String QUERY =
            "SELECT s.client_id, SUM(CASE WHEN r.status='UNKNOWN' OR (r.status='RUNNING' AND"
                + " r.lease_until<=?) THEN 1 ELSE 0 END) AS blocked, MAX(CASE WHEN"
                + " r.status='UNKNOWN' OR (r.status='RUNNING' AND r.lease_until<=?) THEN"
                + " GREATEST(0,?-r.created_at)/1000.0 ELSE 0 END) AS oldest, MAX(CASE WHEN"
                + " s.enabled=TRUE AND s.active_run IS NULL THEN"
                + " GREATEST(0,?-s.next_run_at)/(s.interval_seconds*1000.0) ELSE 0 END) AS overdue"
                + " FROM agent_application_schedule s LEFT JOIN agent_application_schedule_run r ON"
                + " r.run_id=s.active_run GROUP BY s.client_id ORDER BY s.client_id LIMIT "
                    + MAX_CLIENTS;

    private record Health(long blocked, double oldest, double overdue) {}

    private final JdbcTemplate db;
    private final MeterRegistry meters;
    private final Map<String, List<Meter>> registered = new HashMap<>();
    private volatile Map<String, Health> snapshot = Map.of();

    public ScheduleMetrics(
            JdbcTemplate source,
            MeterRegistry meters,
            @Value("${agent.kafka.enabled:false}") boolean relayEnabled) {
        db = new JdbcTemplate(Objects.requireNonNull(source.getDataSource()));
        db.setQueryTimeout(3);
        this.meters = meters;
        Gauge.builder("agent.outbox.relay.enabled", () -> relayEnabled ? 1 : 0).register(meters);
    }

    @Scheduled(fixedDelayString = "${agent.metrics.refresh-ms:5000}")
    public synchronized void collect() {
        long now = DatabaseClock.now(db);
        Map<String, Health> next = new LinkedHashMap<>();
        db.query(
                QUERY,
                r -> {
                    next.put(
                            r.getString("client_id"),
                            new Health(
                                    r.getLong("blocked"),
                                    r.getDouble("oldest"),
                                    r.getDouble("overdue")));
                },
                now,
                now,
                now,
                now);
        snapshot = Map.copyOf(next);
        registered
                .entrySet()
                .removeIf(
                        entry -> {
                            if (next.containsKey(entry.getKey())) return false;
                            entry.getValue().forEach(meters::remove);
                            return true;
                        });
        for (String client : next.keySet()) {
            registered.computeIfAbsent(
                    client,
                    key ->
                            List.of(
                                    Gauge.builder(
                                                    "agent.schedule.blocked.runs",
                                                    this,
                                                    v -> v.health(key).blocked())
                                            .tag("client_id", key)
                                            .register(meters),
                                    Gauge.builder(
                                                    "agent.schedule.blocked.oldest.seconds",
                                                    this,
                                                    v -> v.health(key).oldest())
                                            .tag("client_id", key)
                                            .register(meters),
                                    Gauge.builder(
                                                    "agent.schedule.overdue.intervals",
                                                    this,
                                                    v -> v.health(key).overdue())
                                            .tag("client_id", key)
                                            .register(meters)));
        }
    }

    private Health health(String client) {
        return snapshot.getOrDefault(client, new Health(0, 0, 0));
    }
}
