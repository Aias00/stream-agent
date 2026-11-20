package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

import java.util.*;

/** One bounded registry dispatch pass on ApplicationScheduleMaintenance's existing timer. */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class RegisteredScheduleExecutor implements ApplicationScheduleExecutor {
    private final JdbcTemplate db;
    private final ApplicationScheduleJobs jobs;
    private long lastDue = -1;
    private String lastClient = "", lastSchedule = "";

    public RegisteredScheduleExecutor(JdbcTemplate db, ApplicationScheduleJobs jobs) {
        this.db = db;
        this.jobs = jobs;
    }

    @Override
    public synchronized void executeReady() {
        // Cursor rotation prevents a permanently denied earliest job monopolizing every pass.
        var types = jobs.types().stream().sorted().toList();
        if (types.isEmpty()) return;
        var args = new ArrayList<Object>();
        args.add(org.streamagent.infrastructure.persistence.DatabaseClock.now(db));
        args.add(lastDue);
        args.add(lastDue);
        args.add(lastClient);
        args.add(lastClient);
        args.add(lastSchedule);
        args.addAll(types);
        var rows =
                db.queryForList(
                        "SELECT s.* FROM agent_application_schedule s JOIN"
                            + " agent_application_schedule_due d ON d.client_id=s.client_id AND"
                            + " d.schedule_id=s.schedule_id AND d.schedule_revision=s.revision AND"
                            + " d.due_at=s.next_run_at JOIN agent_api_client c ON"
                            + " c.client_id=s.client_id WHERE s.enabled=TRUE AND c.enabled=TRUE AND"
                            + " s.deleted_at=0 AND s.active_run IS NULL AND s.next_run_at<=? AND"
                            + " (s.next_run_at>? OR (s.next_run_at=? AND (s.client_id>? OR"
                            + " (s.client_id=? AND s.schedule_id>?)))) AND s.job_type IN ("
                                + String.join(",", Collections.nCopies(types.size(), "?"))
                                + ") ORDER BY"
                                + " s.next_run_at,s.client_id,s.schedule_id LIMIT 16",
                        args.toArray());
        if (rows.isEmpty()) {
            lastDue = -1;
            lastClient = "";
            lastSchedule = "";
            return;
        }
        for (var s : rows) {
            lastDue = ((Number) s.get("next_run_at")).longValue();
            lastClient = (String) s.get("client_id");
            lastSchedule = (String) s.get("schedule_id");
            try {
                jobs.execute(
                        new ApplicationScheduleJobs.Selection(
                                lastClient,
                                lastSchedule,
                                ((Number) s.get("revision")).longValue(),
                                lastDue,
                                (String) s.get("job_key"),
                                (String) s.get("job_type"),
                                (String) s.get("business_tenant"),
                                (String) s.get("business_subject")));
            } catch (RuntimeException unavailable) {
                /* isolate handler failure; leases/UNKNOWN remain authoritative */
            }
        }
    }
}
