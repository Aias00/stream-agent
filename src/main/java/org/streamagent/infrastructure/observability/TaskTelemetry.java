package org.streamagent.infrastructure.observability;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;

import java.util.*;

/** Best-effort, bounded tracing of durable task boundaries. Never the task's state authority. */
@Component
public class TaskTelemetry {
    public record Link(
            String parent, Map<String, String> attributes, long createdAt, long queuedAt) {
        public Link {
            parent = ExecutionTelemetry.validParent(parent) ? parent : "";
            attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        }
    }

    public record OutputPosition(long sequence, long firstOutputAt) {}

    public record CompletionState(
            String runStatus, String resultValidation, boolean epochMatches) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate db;
    private final ExecutionTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.observability.ai.content-mode:off}")
    private String contentMode = "off";

    @org.springframework.beans.factory.annotation.Value(
            "${agent.observability.ai.max-content-characters:2000}")
    private int contentLimit = 2000;

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.model.AiContentSanitizer>
            sanitizers;

    private boolean content(ExecutionTelemetry.Scope span, String direction, String raw) {
        if (!"redacted".equals(contentMode)) return false;
        try {
            var sanitizer = sanitizers == null ? null : sanitizers.getIfAvailable();
            String safe = sanitizer == null ? null : sanitizer.sanitize(direction, raw);
            if (safe == null) {
                span.tag("ai.content." + direction + ".omitted", "sanitizer_declined");
                return false;
            }
            int end = Math.min(safe.length(), contentLimit);
            if (end > 0 && end < safe.length() && Character.isHighSurrogate(safe.charAt(end - 1)))
                end--;
            span.tag("langfuse.observation." + direction, safe.substring(0, end));
            span.tag("langfuse.trace." + direction, safe.substring(0, end));
            span.tag("ai.content." + direction + ".characters", String.valueOf(safe.length()));
            if (end < safe.length()) span.tag("ai.content." + direction + ".truncated", "true");
            span.tag("ai.content.mode", "redacted");
            return true;
        } catch (Exception ignored) {
            span.tag("ai.content." + direction + ".omitted", "sanitizer_failed");
            return false;
        }
    }

    public TaskTelemetry(JdbcTemplate db, ExecutionTelemetry telemetry) {
        this.db = db;
        this.telemetry = telemetry;
    }

    public static Link emptyLink(String parent) {
        return new Link(parent, Map.of(), 0, 0);
    }

    public String context() {
        try {
            return telemetry.context();
        } catch (RuntimeException failure) {
            return "";
        }
    }

    /**
     * Called only with an internally owned or already-authorized run, once per boundary, never per
     * token.
     */
    public Link loadRun(String runId) {
        try {
            var rows =
                    db.queryForList(
                            """
                            SELECT r.trace_parent,r.session_id,r.created_at,r.execution_epoch,
                                   c.conversation_id,c.client_id AS conversation_client_id,c.capability_id AS conversation_capability_id,c.capability_version AS conversation_capability_version,ct.turn_id,
                                   t.task_id,t.client_id,t.capability_id,t.capability_version,t.protocol_version,t.business_reference_json,s.tenant_id,s.user_id,bs.tenant_hash,bs.subject_hash,wa.work_id,wa.input_id AS work_input_id,wa.attempt_id AS work_attempt_id,w.workflow_id,w.node_id,w.node_kind,w.round_no,wna.attempt_no AS workflow_attempt,p.execution_mode,
                                   (SELECT MAX(j.occurred_at) FROM agent_run_transition j
                                    WHERE j.run_id=r.run_id AND j.kind='RUN' AND j.to_status='CREATED') AS queued_at
                            FROM agent_run r LEFT JOIN agent_api_task t ON t.run_id=r.run_id
                            LEFT JOIN agent_session s ON s.session_id=r.session_id
                            LEFT JOIN agent_conversation c ON c.session_id=r.session_id
                            LEFT JOIN agent_conversation_turn ct ON ct.run_id=r.run_id
                            LEFT JOIN agent_api_session_scope bs ON bs.session_id=r.session_id AND bs.client_id=t.client_id
                            LEFT JOIN agent_work_attempt wa ON wa.task_id=t.task_id
                            LEFT JOIN agent_api_workflow_node_attempt wna ON wna.task_id=t.task_id
                            LEFT JOIN agent_api_workflow_node w ON w.task_id=t.task_id OR (w.workflow_id=wna.workflow_id AND w.node_id=wna.node_id)
                            LEFT JOIN agent_api_workflow p ON p.workflow_id=w.workflow_id WHERE r.run_id=?
                            """,
                            runId);
            if (rows.isEmpty()) return emptyLink("");
            var row = rows.getFirst();
            var tags = new LinkedHashMap<String, String>();
            tags.put("run.id", runId);
            tags.put("session.id", (String) row.get("session_id"));
            tags.put("execution.epoch", row.get("execution_epoch").toString());
            tags.put("langfuse.observation.metadata.run_id", runId);
            tags.put(
                    "langfuse.observation.metadata.execution_epoch",
                    row.get("execution_epoch").toString());
            if (row.get("task_id") != null) {
                tags.put("api.task_id", row.get("task_id").toString());
                tags.put("api.client_id", row.get("client_id").toString());
                tags.put("api.protocol_version", row.get("protocol_version").toString());
                tags.put("langfuse.observation.metadata.task_id", row.get("task_id").toString());
                tags.put(
                        "langfuse.observation.metadata.client_id", row.get("client_id").toString());
                tags.put(
                        "langfuse.observation.metadata.protocol_version",
                        row.get("protocol_version").toString());
                tags.put("langfuse.trace.metadata.task_id", row.get("task_id").toString());
            }
            if (row.get("work_id") != null) {
                for (var field :
                        Map.of(
                                        "work_id",
                                        "work.id",
                                        "work_input_id",
                                        "work.input_id",
                                        "work_attempt_id",
                                        "work.attempt_id")
                                .entrySet()) {
                    String value = row.get(field.getKey()).toString();
                    tags.put(field.getValue(), value);
                    tags.put("langfuse.observation.metadata." + field.getKey(), value);
                }
                tags.put("langfuse.trace.metadata.work_id", row.get("work_id").toString());
            }
            if (row.get("workflow_id") != null) {
                if (row.get("workflow_attempt") != null)
                    tags.put("workflow.attempt", row.get("workflow_attempt").toString());
                tags.put("workflow.id", row.get("workflow_id").toString());
                tags.put("workflow.node_id", row.get("node_id").toString());
                tags.put("langfuse.trace.metadata.workflow_id", row.get("workflow_id").toString());
                tags.put(
                        "langfuse.observation.metadata.workflow_id",
                        row.get("workflow_id").toString());
                tags.put(
                        "langfuse.observation.metadata.workflow_node_id",
                        row.get("node_id").toString());
                tags.put("execution.mode", row.get("execution_mode").toString());
                tags.put("workflow.node_kind", row.get("node_kind").toString());
                tags.put("workflow.round", row.get("round_no").toString());
                tags.put(
                        "langfuse.observation.metadata.execution_mode",
                        row.get("execution_mode").toString());
            }
            if (row.get("capability_id") != null) {
                String name = row.get("capability_id") + "@" + row.get("capability_version");
                tags.put("langfuse.trace.name", name);
                tags.put(
                        "langfuse.observation.metadata.capability_id",
                        row.get("capability_id").toString());
                tags.put(
                        "langfuse.observation.metadata.capability_version",
                        row.get("capability_version").toString());
            }
            if (row.get("conversation_id") != null) {
                tags.put("conversation.id", row.get("conversation_id").toString());
                tags.put("langfuse.session.id", "conversation-" + row.get("conversation_id"));
                tags.put("api.client_id", row.get("conversation_client_id").toString());
                tags.put(
                        "langfuse.observation.metadata.conversation_id",
                        row.get("conversation_id").toString());
                tags.put(
                        "langfuse.observation.metadata.capability_id",
                        row.get("conversation_capability_id").toString());
                tags.put(
                        "langfuse.observation.metadata.capability_version",
                        row.get("conversation_capability_version").toString());
                tags.put(
                        "langfuse.trace.name",
                        row.get("conversation_capability_id")
                                + "@"
                                + row.get("conversation_capability_version"));
                if (row.get("turn_id") != null) {
                    tags.put("conversation.turn_id", row.get("turn_id").toString());
                    tags.put(
                            "langfuse.observation.metadata.turn_id", row.get("turn_id").toString());
                }
            }
            businessCorrelation(row, tags);
            long created = ((Number) row.get("created_at")).longValue();
            long queued =
                    row.get("queued_at") instanceof Number value ? value.longValue() : created;
            return new Link((String) row.get("trace_parent"), tags, created, queued);
        } catch (RuntimeException unavailable) {
            return emptyLink("");
        }
    }

    /**
     * Only explicitly opted-in, bounded identifiers; never export arbitrary business references.
     */
    private static void businessCorrelation(Map<String, Object> row, Map<String, String> tags) {
        if (row.get("client_id") == null
                || !(row.get("business_reference_json") instanceof String reference)) return;
        try {
            var node = JSON.readTree(reference);
            var name = node.path("trace_name");
            if (name.isTextual()
                    && !name.textValue().isBlank()
                    && name.textValue().length() <= 128
                    && name.textValue()
                            .codePoints()
                            .noneMatch(
                                    c ->
                                            Character.isISOControl(c)
                                                    || Character.getType(c) == Character.FORMAT)) {
                tags.put("langfuse.trace.name", name.textValue());
                tags.put("langfuse.observation.metadata.task_name", name.textValue());
            }
            var attempt = node.path("attempt");
            if (attempt.isTextual() && attempt.textValue().matches("[1-9][0-9]{0,5}"))
                tags.put("langfuse.observation.metadata.business_attempt", attempt.textValue());
            var id = node.path("correlation_id");
            if (!id.isTextual() || !id.textValue().matches("[A-Za-z0-9_.:-]{1,128}")) return;
            String correlation = id.textValue();
            tags.put("business.correlation_id", correlation);
            tags.put("langfuse.observation.metadata.business_correlation_id", correlation);
            tags.put("langfuse.trace.metadata.business_correlation_id", correlation);
            // Independent task traces form a session; never claim an invented parent/child
            // relationship.
            var scope =
                    List.of(
                            row.get("client_id").toString(),
                            Objects.toString(
                                    row.get("tenant_hash"),
                                    Objects.toString(row.get("tenant_id"), "")),
                            Objects.toString(
                                    row.get("subject_hash"),
                                    Objects.toString(row.get("user_id"), "")),
                            correlation);
            tags.put(
                    "langfuse.session.id",
                    "business-" + ApiAccess.hash(JSON.writeValueAsString(scope)));
            var step = node.path("step_id");
            if (step.isTextual() && step.textValue().matches("[A-Za-z0-9_.:-]{1,128}")) {
                tags.put("business.step_id", step.textValue());
                tags.put("langfuse.observation.metadata.business_step_id", step.textValue());
            }
        } catch (java.io.IOException | RuntimeException ignored) {
            /* Tracing never changes task execution. */
        }
    }

    /**
     * Reference-only task envelope: never copies prompt, result body, or arbitrary business
     * references.
     */
    public void input(ExecutionTelemetry.Scope span, Link link) {
        try {
            if ("redacted".equals(contentMode) && link.attributes().containsKey("run.id")) {
                var inputs =
                        db.queryForList(
                                "SELECT input_text FROM agent_run WHERE run_id=?",
                                String.class,
                                link.attributes().get("run.id"));
                if (!inputs.isEmpty() && content(span, "input", inputs.getFirst())) return;
            }
            var envelope = new LinkedHashMap<String, String>();
            envelope.put("content_capture", "reference_only");
            for (String key :
                    List.of(
                            "api.task_id",
                            "run.id",
                            "conversation.id",
                            "conversation.turn_id",
                            "langfuse.observation.metadata.capability_id",
                            "langfuse.observation.metadata.capability_version",
                            "business.step_id"))
                if (link.attributes().containsKey(key))
                    envelope.put(key, link.attributes().get(key));
            String encoded = JSON.writeValueAsString(envelope);
            span.tag("langfuse.observation.input", encoded);
            span.tag("langfuse.trace.input", encoded);
        } catch (Exception ignored) {
        }
    }

    public void output(ExecutionTelemetry.Scope span, String run, long epoch) {
        try {
            var state = completionState(run, epoch);
            if (state == null) return;
            if (state.epochMatches() && "redacted".equals(contentMode)) {
                var outputs =
                        db.queryForList(
                                "SELECT output_text FROM agent_run WHERE run_id=? AND"
                                        + " execution_epoch=?",
                                String.class,
                                run,
                                epoch);
                if (!outputs.isEmpty()
                        && !outputs.getFirst().isBlank()
                        && content(span, "output", outputs.getFirst())) return;
            }
            String encoded =
                    JSON.writeValueAsString(
                            Map.of(
                                    "run_id",
                                    run,
                                    "status",
                                    state.runStatus(),
                                    "result_validation",
                                    state.resultValidation(),
                                    "epoch_matches",
                                    state.epochMatches(),
                                    "content_capture",
                                    "reference_only"));
            span.tag("langfuse.observation.output", encoded);
            span.tag("langfuse.trace.output", encoded);
        } catch (Exception ignored) {
        }
    }

    public OutputPosition outputPosition(String runId, long epoch) {
        try {
            var rows =
                    db.queryForList(
                            "SELECT output_seq,first_output_at FROM agent_run WHERE run_id=? AND"
                                    + " execution_epoch=?",
                            runId,
                            epoch);
            if (rows.isEmpty()) return null;
            var row = rows.getFirst();
            return new OutputPosition(
                    ((Number) row.get("output_seq")).longValue(),
                    ((Number) row.get("first_output_at")).longValue());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public CompletionState completionState(String runId, long epoch) {
        try {
            var rows =
                    db.queryForList(
                            "SELECT r.status,r.execution_epoch,t.result_status FROM agent_run r"
                                    + " LEFT JOIN agent_api_task t ON t.run_id=r.run_id WHERE"
                                    + " r.run_id=?",
                            runId);
            if (rows.isEmpty()) return null;
            var row = rows.getFirst();
            return new CompletionState(
                    (String) row.get("status"),
                    Objects.toString(row.get("result_status"), ""),
                    ((Number) row.get("execution_epoch")).longValue() == epoch);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public Observation start(String operation, Link link) {
        return start(operation, link, Map.of());
    }

    public Observation start(String operation, Link link, Map<String, String> extra) {
        Link selected = link == null ? emptyLink("") : link;
        try {
            var tags = attributes(selected, extra);
            return new Observation(
                    telemetry.detached(operation, selected.parent(), tags), selected.parent());
        } catch (RuntimeException unavailable) {
            return new Observation(null, selected.parent());
        }
    }

    private static Map<String, String> attributes(Link link, Map<String, String> extra) {
        var tags = new HashMap<>(link.attributes());
        tags.put("langfuse.observation.type", "span");
        tags.putAll(extra);
        return tags;
    }

    public void interval(
            String operation,
            Link link,
            Map<String, String> extra,
            long startedAt,
            long finishedAt) {
        if (startedAt <= 0 || finishedAt < startedAt) return;
        Observation span = null;
        try {
            span =
                    new Observation(
                            telemetry.detachedAt(
                                    operation, link.parent(), attributes(link, extra), startedAt),
                            link.parent());
            span.closeAt(finishedAt);
        } catch (RuntimeException unavailable) {
            if (span != null) span.close();
        }
    }

    public static final class Observation implements AutoCloseable {
        private final ExecutionTelemetry.Scope span;
        private final String fallback;

        private Observation(ExecutionTelemetry.Scope span, String fallback) {
            this.span = span;
            this.fallback = fallback;
        }

        public String parent() {
            try {
                return span == null ? fallback : span.parent();
            } catch (RuntimeException unavailable) {
                return fallback;
            }
        }

        public void tag(String key, String value) {
            try {
                if (span != null) span.tag(key, value);
            } catch (RuntimeException ignored) {
            }
        }

        /** Do not export exception messages, request payloads, credentials or consumer names. */
        public void error(Throwable failure) {
            try {
                if (span != null) span.error("operation_failed");
            } catch (RuntimeException ignored) {
            }
        }

        public void cancelled() {
            try {
                if (span != null) span.cancelled();
            } catch (RuntimeException ignored) {
            }
        }

        @Override
        public void close() {
            try {
                if (span != null) span.close();
            } catch (RuntimeException ignored) {
            }
        }

        private void closeAt(long finishedAt) {
            try {
                if (span != null) span.closeAt(finishedAt);
            } catch (RuntimeException ignored) {
            }
        }
    }
}
