package org.streamagent.domain.access;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * Shared application execution admission. All mutations hold the existing client lock. Snapshots
 * are advisory, never a capacity reservation or a promise of provider throughput.
 */
public final class ExecutionAdmission {
    private final JdbcTemplate db;

    public ExecutionAdmission(JdbcTemplate db) {
        this.db = db;
    }

    public record Capacity(String resource, int active, int limit, int available) {
        Map<String, Object> wire() {
            return Map.of(
                    "resource",
                    resource,
                    "active",
                    active,
                    "limit",
                    limit,
                    "available",
                    available,
                    "can_submit",
                    available > 0);
        }
    }

    public Capacity tasks(ApiAccess.Client client) {
        int active =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task t JOIN agent_run r ON"
                                + " t.run_id=r.run_id WHERE t.client_id=? AND r.status IN"
                                + " ('CREATED','RUNNING')",
                        Integer.class,
                        client.id());
        return capacity("tasks", active, client.maxPending());
    }

    public Capacity executions(ApiAccess.Client client) {
        int active =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_workflow WHERE client_id=? AND status IN"
                                + " ('QUEUED','RUNNING')",
                        Integer.class,
                        client.id());
        return capacity("executions", active, Math.min(64, client.maxPending()));
    }

    private Capacity capacity(String resource, int active, int limit) {
        return new Capacity(resource, active, limit, Math.max(0, limit - active));
    }

    public void requireTasks(ApiAccess.Client client) {
        require(tasks(client), "QUEUE_LIMITED");
    }

    public void requireExecutions(ApiAccess.Client client, String code) {
        require(executions(client), code);
    }

    private void require(Capacity capacity, String code) {
        if (capacity.available() == 0) throw new ApiProblem(429, code, capacity.wire());
    }

    public Map<String, Object> snapshot(ApiAccess.Client client) {
        var tasks = tasks(client);
        var executions = executions(client);
        return Map.of(
                "protocol_version",
                "1",
                "advisory",
                true,
                "tasks",
                tasks.wire(),
                "executions",
                executions.wire(),
                "max_running",
                client.maxRunning(),
                "dispatch_available",
                Math.max(0, Math.min(tasks.available(), client.maxRunning() - tasks.active())),
                "retry_after_seconds",
                1);
    }
}
