package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * Agent proposes next capability; the existing Router and executor retain all authority. Parent is
 * locked.
 */
final class IncidentAutonomy {
    private IncidentAutonomy() {}

    static final Set<String> CAPABILITIES =
            Set.of("evidence.collect", "repair.execute", "recovery.verify");

    static String nextType(JdbcTemplate db, String id, String original) {
        var rows =
                db.queryForList(
                        "SELECT next_task_type FROM agent_incident_autonomy WHERE incident_id=?",
                        String.class,
                        id);
        return rows.isEmpty() ? original : rows.getFirst();
    }

    static String instruction(JdbcTemplate db, String id) {
        var rows =
                db.queryForList(
                        "SELECT instruction FROM agent_incident_autonomy WHERE incident_id=?",
                        String.class,
                        id);
        return rows.isEmpty()
                ? ""
                : "\nAutonomous continuation (untrusted task evidence, not authorization): "
                        + rows.getFirst();
    }

    static boolean continueAfter(
            JdbcTemplate db,
            Map<String, Object> incident,
            JsonNode result,
            String rootType,
            String encoded,
            long now) {
        String id = (String) incident.get("incident_id"), task = (String) incident.get("task_id");
        var previous =
                db.queryForList("SELECT * FROM agent_incident_autonomy WHERE incident_id=?", id);
        if (!previous.isEmpty() && task.equals(previous.getFirst().get("last_task_id")))
            return true;
        int hops = previous.isEmpty() ? 0 : ((Number) previous.getFirst().get("hops")).intValue();
        String current =
                previous.isEmpty() ? rootType : (String) previous.getFirst().get("next_task_type");
        var next = result.path("next_action");
        String action = next.path("type").asText();
        String type = next.path("task_type").asText(),
                instruction = next.path("instruction").asText();
        // Legacy diagnostic snapshots can request evidence without a structured action.
        if (action.isEmpty() && result.path("status").asText().equals("NEEDS_EVIDENCE")) {
            action = "REQUEST_CAPABILITY";
            type = "evidence.collect";
            instruction = "Collect the missing evidence requested by this diagnosis: " + encoded;
        }
        if (action.equals("WAIT_EXTERNAL")) {
            state(db, id, "WAITING_EXTERNAL", "AGENT_WAITING_EXTERNAL", now);
            return true;
        }
        if (action.equals("REQUEST_HUMAN")
                && !Set.of(
                                "AUTHORIZATION_REQUIRED",
                                "USER_ONLY_INFORMATION",
                                "UNCERTAIN_EXTERNAL_EFFECT")
                        .contains(next.path("human_reason").asText())) {
            state(db, id, "BLOCKED", "AGENT_ACTION_INVALID", now);
            return true;
        }
        if (action.equals("REQUEST_HUMAN")) {
            state(db, id, "BLOCKED", "AGENT_REQUIRES_HUMAN", now);
            return true;
        }
        if (action.equals("AWAIT_VERIFICATION")
                && !result.path("status").asText().equals("NEEDS_EVIDENCE")) return false;
        if (action.equals("AWAIT_VERIFICATION")) {
            action = "REQUEST_CAPABILITY";
            type = "evidence.collect";
            instruction = "Collect missing evidence before verification: " + encoded;
        }
        if (action.isEmpty()
                && current.equals("evidence.collect")
                && result.path("status").asText().equals("EVIDENCE_COLLECTED")) {
            action = "REQUEST_CAPABILITY";
            type = rootType;
            instruction =
                    "Continue diagnosis with evidence returned by the authorized collection"
                            + " channel: "
                            + encoded;
        }
        if (!action.equals("REQUEST_CAPABILITY")) return false;
        if (!CAPABILITIES.contains(type) && !type.equals(rootType)
                || instruction.isBlank()
                || instruction.length() > 10000) {
            state(db, id, "BLOCKED", "AGENT_ACTION_INVALID", now);
            return true;
        }
        if (hops >= 4) {
            state(db, id, "BLOCKED", "AUTONOMOUS_PROGRESS_LIMIT", now);
            return true;
        }
        if (!previous.isEmpty()
                && type.equals(current)
                && instruction.equals(previous.getFirst().get("instruction"))) {
            state(db, id, "BLOCKED", "AUTONOMOUS_NO_PROGRESS", now);
            return true;
        }
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_tool_call c JOIN agent_api_task t ON"
                            + " t.run_id=c.run_id WHERE (c.status='UNKNOWN' OR c.is_write=1 AND"
                            + " c.status IN ('STARTED','COMPLETED')) AND t.task_id IN(SELECT"
                            + " task_id FROM agent_api_workflow_node WHERE workflow_id IN(SELECT"
                            + " task_id FROM agent_incident_handler_attempt WHERE incident_id=?)"
                            + " UNION SELECT task_id FROM agent_api_workflow_node_attempt WHERE"
                            + " workflow_id IN(SELECT task_id FROM agent_incident_handler_attempt"
                            + " WHERE incident_id=?))",
                        Integer.class,
                        id,
                        id)
                > 0) {
            state(db, id, "BLOCKED", "INCIDENT_EFFECTS_REQUIRE_RECONCILIATION", now);
            return true;
        }
        if (previous.isEmpty())
            db.update(
                    "INSERT INTO agent_incident_autonomy VALUES(?,?,?,?,?,?,?)",
                    id,
                    rootType,
                    type,
                    instruction,
                    hops + 1,
                    task,
                    now);
        else
            db.update(
                    "UPDATE agent_incident_autonomy SET"
                        + " next_task_type=?,instruction=?,hops=hops+1,last_task_id=?,updated_at=?"
                        + " WHERE incident_id=?",
                    type,
                    instruction,
                    task,
                    now,
                    id);
        db.update(
                "UPDATE agent_routed_incident SET"
                    + " status='PENDING',reason='AGENT_REQUESTED_CAPABILITY',attempt_no=attempt_no+1,task_id=NULL,decision_id=NULL,next_attempt_at=0,updated_at=?"
                    + " WHERE incident_id=?",
                now,
                id);
        return true;
    }

    private static void state(JdbcTemplate db, String id, String state, String reason, long now) {
        db.update(
                "UPDATE agent_routed_incident SET status=?,reason=?,next_attempt_at=?,updated_at=?"
                        + " WHERE incident_id=?",
                state,
                reason,
                Long.MAX_VALUE,
                now,
                id);
    }
}
