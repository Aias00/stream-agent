package org.streamagent.worker.execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ClientObservations;

@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "agent.api.enabled",
        havingValue = "true")
public final class ClientObservationMaintenance {
    private final JdbcTemplate db;

    public ClientObservationMaintenance(JdbcTemplate db) {
        this.db = db;
    }

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean preserveImportedHistory;

    @Scheduled(fixedDelay = 60000)
    public void cleanup() {
        if(preserveImportedHistory)return;
        long cutoff =
                org.streamagent.infrastructure.persistence.DatabaseClock.now(db)
                        - ClientObservations.RETENTION;
        for (var row :
                db.queryForList(
                        "SELECT task_id,observation_id FROM agent_client_observation WHERE"
                                + " observed_at<? ORDER BY observed_at LIMIT 256",
                        cutoff))
            db.update(
                    "DELETE FROM agent_client_observation WHERE task_id=? AND observation_id=? AND"
                            + " observed_at<?",
                    row.get("task_id"),
                    row.get("observation_id"),
                    cutoff);
    }
}
