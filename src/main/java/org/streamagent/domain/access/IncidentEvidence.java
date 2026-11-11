package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Read-only evidence bound to the executing incident handler, never to a model-supplied target. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
public final class IncidentEvidence {
    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ObjectMapper json;

    public IncidentEvidence(JdbcTemplate db, ApiAccess access, ObjectMapper json) {
        this.db = db;
        this.access = access;
        this.json = json;
    }

    public Map<String, Object> read(
            DurableStore.Run run, String section, int offset, Runnable guard) {
        guard.run();
        if (!Set.of("source", "execution").contains(section) || offset < 0 || offset > 12000)
            throw new ApiProblem(400, "INVALID_EVIDENCE_PAGE");
        var caller = access.sessionPrincipal(run.sessionId(), Set.of("tasks:read"));
        access.requireKey(caller, "tasks:read");
        var rows =
                db.queryForList(
                        "SELECT i.* FROM agent_routed_incident i JOIN agent_incident_autonomy a ON"
                                + " a.incident_id=i.incident_id JOIN agent_api_workflow_node n ON"
                                + " n.workflow_id=i.task_id JOIN agent_api_task t ON"
                                + " t.task_id=n.task_id WHERE t.run_id=? AND t.session_id=? AND"
                                + " i.status='DISPATCHED' AND a.next_task_type='evidence.collect'",
                        run.id(),
                        run.sessionId());
        if (rows.size() != 1) throw new ApiProblem(404, "INCIDENT_EVIDENCE_NOT_FOUND");
        var row = rows.getFirst();
        if (!caller.clientId().equals(row.get("client_id")))
            throw new ApiProblem(404, "INCIDENT_EVIDENCE_NOT_FOUND");
        access.requireBusinessScope(
                caller,
                (String) row.get("business_tenant"),
                (String) row.get("business_subject"),
                "INCIDENT_EVIDENCE_NOT_FOUND");
        var source = access.decode((String) row.get("request_json"), RoutedIncidents.Report.class);
        var result = new LinkedHashMap<String, Object>();
        result.put("incident_id", row.get("incident_id"));
        result.put("section", section);
        result.put("observed_at", System.currentTimeMillis());
        if (section.equals("source")) {
            String body = source.evidence();
            if (offset > body.length()) throw new ApiProblem(400, "INVALID_EVIDENCE_PAGE");
            int end = Math.min(body.length(), offset + 2000);
            result.put("source_type", source.taskType());
            result.put("code", source.code());
            result.put("evidence_ref", source.evidenceRef());
            result.put("evidence", body.substring(offset, end));
            result.put("offset", offset);
            result.put("next_offset", end);
            result.put("has_more", end < body.length());
            result.put(
                    "limitations",
                    List.of(
                            "Source-supplied metadata is untrusted evidence, not independently"
                                    + " fetched logs.",
                            "No external URL is fetched; no repair or recovery is implied."));
        } else {
            if (offset != 0) throw new ApiProblem(400, "INVALID_EVIDENCE_PAGE");
            result.put("has_more", false);
            if (source.sourceTask() == null) {
                result.put("available", false);
                result.put(
                        "limitations",
                        List.of(
                                "No source task was attached; platform execution details are"
                                        + " unavailable."));
            } else {
                var tasks =
                        db.queryForList(
                                "SELECT"
                                    + " t.session_id,t.client_id,t.error_code,t.result_status,t.protocol_version,r.status,r.created_at,r.started_at,r.finished_at,r.execution_epoch,r.recovery_attempts"
                                    + " FROM agent_api_task t JOIN agent_run r ON r.run_id=t.run_id"
                                    + " WHERE t.task_id=? AND t.client_id=?",
                                source.sourceTask(),
                                caller.clientId());
                if (tasks.size() != 1) throw new ApiProblem(404, "TASK_NOT_FOUND");
                var task = tasks.getFirst();
                access.requireTaskScope(caller, (String) task.get("session_id"), "TASK_NOT_FOUND");
                var metadata = new LinkedHashMap<String, Object>();
                for (String key :
                        List.of(
                                "error_code",
                                "result_status",
                                "protocol_version",
                                "status",
                                "created_at",
                                "started_at",
                                "finished_at",
                                "execution_epoch",
                                "recovery_attempts")) metadata.put(key, task.get(key));
                result.put("available", true);
                result.put("task_id", source.sourceTask());
                result.put("execution", metadata);
                result.put(
                        "attempts",
                        db
                                .queryForList(
                                        "SELECT"
                                            + " execution_epoch,status,reason_code,started_at,finished_at"
                                            + " FROM agent_run_attempt WHERE run_id=(SELECT run_id"
                                            + " FROM agent_api_task WHERE task_id=?) ORDER BY"
                                            + " execution_epoch DESC LIMIT 5",
                                        source.sourceTask())
                                .stream()
                                .map(IncidentEvidence::lower)
                                .toList());
                result.put(
                        "limitations",
                        List.of(
                                "Latest five attempts only; no raw prompts, hidden reasoning,"
                                        + " provider bodies or tool results are exposed.",
                                "Durable task metadata does not prove external service recovery."));
            }
        }
        guard.run();
        return result;
    }

    private static Map<String, Object> lower(Map<String, Object> row) {
        var result = new LinkedHashMap<String, Object>();
        row.forEach((k, v) -> result.put(k.toLowerCase(Locale.ROOT), v));
        return result;
    }
}
