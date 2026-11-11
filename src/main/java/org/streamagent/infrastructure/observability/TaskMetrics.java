package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;

/** Durable aggregates are recomputed, never incremented on replay or cache reads. */
@Component
public class TaskMetrics {
    public static final Set<String> STATUSES =
            Set.of("CREATED", "RUNNING", "COMPLETED", "FAILED", "CANCELLED", "RECOVERY_REQUIRED");
    private final JdbcTemplate db;

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Snapshot(
            Map<String, Long> counts,
            Map<String, Long> toolCounts,
            long pendingOutbox,
            long unreceived,
            long toolPermits,
            long modelPermits,
            long collectedAt) {
        public Snapshot(
                Map<String, Long> counts,
                Map<String, Long> toolCounts,
                long pendingOutbox,
                long unreceived,
                long toolPermits,
                long collectedAt) {
            this(counts, toolCounts, pendingOutbox, unreceived, toolPermits, 0, collectedAt);
        }

        public Snapshot {
            if (counts == null
                    || toolCounts == null
                    || collectedAt < 0
                    || pendingOutbox < 0
                    || unreceived < 0
                    || toolPermits < 0
                    || modelPermits < 0)
                throw new IllegalArgumentException("invalid metric snapshot fields");
            counts = Map.copyOf(counts);
            toolCounts = Map.copyOf(toolCounts);
        }
    }

    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of(), 0, 0, 0, 0, 0);
    private final JdbcTemplate aggregates;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final com.fasterxml.jackson.databind.ObjectMapper json =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private final boolean collector;
    private final long refreshMs;

    public TaskMetrics(JdbcTemplate db, MeterRegistry meters) {
        this(
                db,
                meters,
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                java.util.Objects.requireNonNull(db.getDataSource()))),
                new org.streamagent.bootstrap.deployment.DeploymentSettings("all"),
                5000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TaskMetrics(
            JdbcTemplate db,
            MeterRegistry meters,
            org.springframework.transaction.support.TransactionTemplate transactions,
            org.streamagent.bootstrap.deployment.DeploymentSettings deployment,
            @org.springframework.beans.factory.annotation.Value("${agent.metrics.refresh-ms:5000}")
                    long refreshMs) {
        if (refreshMs < 100 || refreshMs > 60000)
            throw new IllegalArgumentException("invalid metric refresh interval");
        this.db = db;
        this.transactions = transactions;
        this.collector = deployment.enabled("worker");
        this.refreshMs = refreshMs;
        aggregates = new JdbcTemplate(java.util.Objects.requireNonNull(db.getDataSource()));
        aggregates.setQueryTimeout(3);
        for (String status : STATUSES)
            Gauge.builder(
                            "agent.tasks.persisted",
                            this,
                            v -> snapshot.counts().getOrDefault(status, 0L))
                    .tag("status", status)
                    .register(meters);
        for (String status : Set.of("STARTED", "COMPLETED", "FAILED", "UNKNOWN"))
            Gauge.builder(
                            "agent.tools.persisted",
                            this,
                            v -> snapshot.toolCounts().getOrDefault(status, 0L))
                    .tag("status", status)
                    .register(meters);
        Gauge.builder("agent.tools.permits", this, v -> snapshot.toolPermits()).register(meters);
        Gauge.builder("agent.models.permits", this, v -> snapshot.modelPermits()).register(meters);
        Gauge.builder("agent.tasks.aggregate.timestamp", this, v -> snapshot.collectedAt() / 1000.0)
                .register(meters);
        Gauge.builder("agent.outbox.pending", this, v -> snapshot.pendingOutbox()).register(meters);
        Gauge.builder("agent.delivery.unreceived", this, v -> snapshot.unreceived())
                .register(meters);
    }

    public Map<String, Object> summary(String session, long since, long until) {
        if (since < 0 || until <= since)
            throw new IllegalArgumentException("invalid metrics time range");
        String filter =
                "created_at>=? AND created_at<?" + (session == null ? "" : " AND session_id=?");
        Object[] args =
                session == null
                        ? new Object[] {since, until}
                        : new Object[] {since, until, session};
        var rows =
                db.query(
                        "SELECT status,COUNT(*) AS tasks,SUM(text_characters) AS"
                            + " text_characters,SUM(audio_bytes) AS audio_bytes,SUM(CASE WHEN"
                            + " started_at>0 THEN started_at-created_at ELSE 0 END) AS"
                            + " queue_ms,SUM(CASE WHEN started_at>0 THEN 1 ELSE 0 END) AS"
                            + " started_tasks,SUM(CASE WHEN first_output_at>0 AND started_at>0 THEN"
                            + " first_output_at-started_at ELSE 0 END) AS first_output_ms,SUM(CASE"
                            + " WHEN first_output_at>0 AND started_at>0 THEN 1 ELSE 0 END) AS"
                            + " first_output_tasks,SUM(CASE WHEN finished_at>0 AND started_at>0"
                            + " THEN finished_at-started_at ELSE 0 END) AS execution_ms,SUM(CASE"
                            + " WHEN finished_at>0 AND started_at>0 THEN 1 ELSE 0 END) AS"
                            + " finished_tasks,SUM(recovery_attempts) AS recovery_attempts FROM"
                            + " agent_run WHERE "
                                + filter
                                + " GROUP BY status ORDER BY status",
                        (r, i) -> {
                            var row = new LinkedHashMap<String, Object>();
                            row.put("status", r.getString("status"));
                            for (String name :
                                    List.of(
                                            "tasks",
                                            "text_characters",
                                            "audio_bytes",
                                            "queue_ms",
                                            "started_tasks",
                                            "first_output_ms",
                                            "first_output_tasks",
                                            "execution_ms",
                                            "finished_tasks",
                                            "recovery_attempts")) row.put(name, r.getLong(name));
                            return row;
                        },
                        args);
        var toolGroups =
                db.query(
                        "SELECT t.status,COUNT(*) AS calls FROM agent_tool_call t JOIN agent_run r"
                                + " ON t.run_id=r.run_id WHERE r.created_at>=? AND r.created_at<?"
                                + (session == null ? "" : " AND t.session_id=?")
                                + " GROUP BY t.status ORDER BY t.status",
                        (r, i) ->
                                Map.<String, Object>of(
                                        "status", r.getString(1), "calls", r.getLong(2)),
                        args);
        return Map.of(
                "since",
                since,
                "until",
                until,
                "groups",
                rows,
                "tool_groups",
                toolGroups,
                "source",
                "durable_database",
                "time_unit",
                "milliseconds");
    }

    public List<Map<String, Object>> runs(String session) {
        return db.query(
                "SELECT"
                    + " run_id,status,trace_parent,retry_of_run,recovery_attempts,created_at,started_at,first_output_at,finished_at,text_characters,audio_bytes"
                    + " FROM agent_run WHERE session_id=? ORDER BY created_at DESC LIMIT 100",
                (r, i) -> {
                    var row = new LinkedHashMap<String, Object>();
                    for (String name : List.of("run_id", "status", "trace_parent", "retry_of_run"))
                        row.put(name, r.getString(name));
                    for (String name :
                            List.of(
                                    "recovery_attempts",
                                    "created_at",
                                    "started_at",
                                    "first_output_at",
                                    "finished_at",
                                    "text_characters",
                                    "audio_bytes")) row.put(name, r.getLong(name));
                    return row;
                },
                session);
    }

    public List<Map<String, Object>> steps(String session, String run) {
        return db.query(
                "SELECT s.step_key,s.status,s.started_at,s.finished_at,s.updated_at FROM agent_step"
                    + " s JOIN agent_run r ON s.run_id=r.run_id WHERE r.session_id=? AND r.run_id=?"
                    + " ORDER BY s.started_at,s.step_key",
                (r, i) -> {
                    var row = new LinkedHashMap<String, Object>();
                    for (String name : List.of("step_key", "status"))
                        row.put(name, r.getString(name));
                    for (String name : List.of("started_at", "finished_at", "updated_at"))
                        row.put(name, r.getLong(name));
                    return row;
                },
                session,
                run);
    }

    @Scheduled(fixedDelayString = "${agent.metrics.refresh-ms:5000}")
    public synchronized void collect() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("metric collection requires fresh transactions");
        // Every role reads one shared snapshot; only a Worker holding the lease scans durable
        // tables.
        loadSnapshot();
        if (!collector) return;
        String token = claim();
        if (token == null) return;
        try {
            var next = aggregate();
            if (publish(token, next)) snapshot = next;
        } catch (Exception failure) {
            try {
                db.update(
                        "UPDATE agent_task_metrics_snapshot SET"
                                + " lease_token=NULL,lease_until=0,next_at=? WHERE slot_id=1 AND"
                                + " lease_token=?",
                        databaseTime() + refreshMs,
                        token);
            } catch (RuntimeException releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("metric snapshot encoding failed", failure);
        }
    }

    private boolean publish(String token, Snapshot next)
            throws com.fasterxml.jackson.core.JsonProcessingException {
        String encoded = json.writeValueAsString(next);
        long now = databaseTime();
        return db.update(
                        "UPDATE agent_task_metrics_snapshot SET"
                            + " snapshot_json=?,collected_at=?,lease_token=NULL,lease_until=0,next_at=?"
                            + " WHERE slot_id=1 AND lease_token=? AND lease_until>?",
                        encoded,
                        next.collectedAt(),
                        now + refreshMs,
                        token,
                        now)
                == 1;
    }

    private void loadSnapshot() {
        var rows =
                db.query(
                        "SELECT snapshot_json,collected_at FROM agent_task_metrics_snapshot WHERE"
                                + " slot_id=1",
                        (row, index) ->
                                row.getLong("collected_at") == 0
                                        ? null
                                        : row.getString("snapshot_json"));
        if (rows.isEmpty())
            throw new IllegalStateException("missing metric snapshot coordination row");
        String encoded = rows.getFirst();
        if (encoded == null) return;
        try {
            var loaded = json.readValue(encoded, Snapshot.class);
            if (loaded == null || loaded.collectedAt() <= 0)
                throw new IllegalArgumentException("missing metric snapshot");
            snapshot = loaded;
        } catch (java.io.IOException | IllegalArgumentException failure) {
            org.slf4j.LoggerFactory.getLogger(TaskMetrics.class)
                    .warn(
                            "Metric snapshot rejected error_detail={}",
                            FailureDiagnostics.describe(failure));
        }
    }

    private String claim() {
        return transactions.execute(
                status -> {
                    var rows =
                            db.queryForList(
                                    "SELECT lease_until,next_at FROM agent_task_metrics_snapshot"
                                            + " WHERE slot_id=1 FOR UPDATE SKIP LOCKED");
                    if (rows.isEmpty()) return null;
                    long now = databaseTime();
                    var row = rows.getFirst();
                    if (((Number) row.get("lease_until")).longValue() > now
                            || ((Number) row.get("next_at")).longValue() > now) return null;
                    String token = UUID.randomUUID().toString();
                    db.update(
                            "UPDATE agent_task_metrics_snapshot SET lease_token=?,lease_until=?"
                                    + " WHERE slot_id=1",
                            token,
                            now + 30000);
                    return token;
                });
    }

    private long databaseTime() {
        return org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
    }

    private Snapshot aggregate() {
        var next = new HashMap<String, Long>();
        aggregates.query(
                "SELECT status,COUNT(*) FROM agent_run GROUP BY status",
                r -> {
                    if (STATUSES.contains(r.getString(1))) next.put(r.getString(1), r.getLong(2));
                });
        long pendingOutbox =
                aggregates.queryForObject(
                        "SELECT COUNT(*) FROM agent_outbox WHERE published=0", Long.class);
        long unreceived =
                aggregates.queryForObject(
                        "SELECT COALESCE(SUM(server_seq-received_seq),0) FROM agent_session",
                        Long.class);
        var tools = new HashMap<String, Long>();
        aggregates.query(
                "SELECT status,COUNT(*) FROM agent_tool_call GROUP BY status",
                r -> {
                    if (Set.of("STARTED", "COMPLETED", "FAILED", "UNKNOWN")
                            .contains(r.getString(1))) tools.put(r.getString(1), r.getLong(2));
                });
        long databaseAt = databaseTime();
        long toolPermits =
                aggregates.queryForObject(
                        "SELECT COUNT(*) FROM agent_tool_permit p WHERE p.lease_until>? OR EXISTS"
                            + " (SELECT 1 FROM agent_sandbox_execution e WHERE e.call_id=p.call_id"
                            + " AND e.status<>'CLEANED')",
                        Long.class,
                        databaseAt);
        long modelPermits =
                aggregates.queryForObject(
                        "SELECT COUNT(*) FROM agent_model_permit WHERE lease_until>?",
                        Long.class,
                        databaseAt);
        return new Snapshot(
                next, tools, pendingOutbox, unreceived, toolPermits, modelPermits, databaseTime());
    }
}
