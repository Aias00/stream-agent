package org.streamagent.infrastructure.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.context.TextTerms;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class ToolLedger {
    public static class UncertainOutcome extends RuntimeException
            implements org.streamagent.domain.execution.RecoveryDecisions.CodedFailure {
        public String recoveryCode() {
            return "EXTERNAL_EFFECT_UNKNOWN";
        }

        public org.streamagent.domain.execution.RecoveryDecisions.Category recoveryCategory() {
            return org.streamagent.domain.execution.RecoveryDecisions.Category
                    .UNKNOWN_EXTERNAL_EFFECT;
        }

        public UncertainOutcome() {
            super("tool outcome uncertain; reconcile before retrying");
        }
    }

    public record Started(String id, boolean cached, String result) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.accounting.CostPolicy costs;

    private final JdbcTemplate db;
    private final DurableStore store;

    public ToolLedger(JdbcTemplate db, DurableStore store) {
        this.db = db;
        this.store = store;
    }

    public Started start(
            DurableStore.Run run,
            int ordinal,
            String providerId,
            String name,
            String arguments,
            String schemaHash) {
        return start(run, ordinal, providerId, name, arguments, schemaHash, false);
    }

    public Started start(
            DurableStore.Run run,
            int ordinal,
            String providerId,
            String name,
            String arguments,
            String schemaHash,
            boolean writes) {
        if (ordinal < 1
                || ordinal > 256
                || !providerId.matches("[A-Za-z0-9_-]{1,128}")
                || !name.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid tool identity");
        String id =
                UUID.nameUUIDFromBytes((run.id() + ":" + ordinal).getBytes(StandardCharsets.UTF_8))
                        .toString();
        String hash = TextTerms.hash(name + ":" + canonicalArguments(arguments));
        var result = new AtomicReference<Started>();
        boolean active =
                store.fenced(
                        run,
                        () -> {
                            var existing =
                                    db.queryForList(
                                            "SELECT arguments_hash,status,result_json FROM"
                                                + " agent_tool_call WHERE run_id=? AND ordinal=?",
                                            run.id(),
                                            ordinal);
                            if (!existing.isEmpty()) {
                                var row = existing.getFirst();
                                if (!hash.equals(row.get("arguments_hash")))
                                    throw new IllegalArgumentException("tool call conflict");
                                if (!Set.of("COMPLETED", "FAILED").contains(row.get("status")))
                                    throw new IllegalStateException(
                                            "prior tool outcome is uncertain; do not repeat"
                                                    + " automatically");
                                result.set(new Started(id, true, (String) row.get("result_json")));
                                return;
                            }
                            String status = "STARTED", body = "", error = "";
                            if (writes) {
                                var prior =
                                        db.queryForList(
                                                "SELECT status,result_json FROM agent_tool_call"
                                                    + " WHERE run_id=? AND is_write=1 AND"
                                                    + " arguments_hash=? ORDER BY ordinal LIMIT 1",
                                                run.id(),
                                                hash);
                                if (!prior.isEmpty()) {
                                    status = (String) prior.getFirst().get("status");
                                    if (!Set.of("COMPLETED", "FAILED").contains(status))
                                        throw new UncertainOutcome();
                                    body = (String) prior.getFirst().get("result_json");
                                    error = "deduplicated_write";
                                }
                            }
                            db.update(
                                    "INSERT INTO"
                                        + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,error_code,created_at,finished_at)"
                                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                    id,
                                    run.id(),
                                    run.sessionId(),
                                    run.epoch(),
                                    ordinal,
                                    providerId,
                                    name,
                                    hash,
                                    schemaHash,
                                    writes ? 1 : 0,
                                    status,
                                    body,
                                    error,
                                    store.now(),
                                    status.equals("STARTED") ? 0 : store.now());
                            result.set(new Started(id, !status.equals("STARTED"), body));
                            store.append(
                                    run.sessionId(),
                                    org.streamagent.proto.ServerEvent.newBuilder()
                                            .setType(
                                                    status.equals("STARTED")
                                                            ? "tool.started"
                                                            : "tool.reused")
                                            .setGenerationId(run.id())
                                            .setText(
                                                    store.json(
                                                            Map.of(
                                                                    "call_id", id, "tool", name,
                                                                    "ordinal", ordinal))));
                        });
        if (!active) throw new CancellationException("tool execution fenced");
        return result.get();
    }

    private static String canonicalArguments(String arguments) {
        try {
            var mapper =
                    new com.fasterxml.jackson.databind.ObjectMapper(
                                    com.fasterxml.jackson.core.JsonFactory.builder()
                                            .enable(
                                                    com.fasterxml.jackson.core.StreamReadFeature
                                                            .STRICT_DUPLICATE_DETECTION)
                                            .build())
                            .enable(
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_TRAILING_TOKENS);
            return mapper.writeValueAsString(canonical(mapper.readTree(arguments), 0));
        } catch (Exception ex) {
            return arguments;
        }
    }

    private static Object canonical(com.fasterxml.jackson.databind.JsonNode node, int level) {
        if (level > 24) throw new IllegalArgumentException("argument depth");
        if (node.isObject()) {
            var map = new TreeMap<String, Object>();
            node.fields()
                    .forEachRemaining(e -> map.put(e.getKey(), canonical(e.getValue(), level + 1)));
            return map;
        }
        if (node.isArray()) {
            var values = new ArrayList<Object>();
            for (var child : node) values.add(canonical(child, level + 1));
            return values;
        }
        if (node.isNumber()) return node.decimalValue().stripTrailingZeros();
        if (node.isBoolean()) return node.asBoolean();
        if (node.isNull()) return null;
        return node.asText();
    }

    public void attempt(DurableStore.Run run, String id, int attempt) {
        if (!store.fenced(
                run,
                () -> {
                    if (db.update(
                                    "UPDATE agent_tool_call SET attempts=? WHERE call_id=? AND"
                                        + " run_id=? AND execution_epoch=? AND status='STARTED'",
                                    attempt,
                                    id,
                                    run.id(),
                                    run.epoch())
                            != 1) throw new IllegalStateException("tool attempt already finalized");
                    String name =
                            db.queryForObject(
                                    "SELECT tool_name FROM agent_tool_call WHERE call_id=?",
                                    String.class,
                                    id);
                    db.update(
                            "INSERT INTO"
                                + " agent_tool_usage(call_id,execution_epoch,attempt_no,run_id,tool_name,price_snapshot,created_at)"
                                + " VALUES(?,?,?,?,?,?,?)",
                            id,
                            run.epoch(),
                            attempt,
                            run.id(),
                            name,
                            costs == null ? null : costs.tool(name),
                            store.now());
                })) throw new CancellationException("tool retry fenced");
    }

    public void finish(DurableStore.Run run, String id, String status, String body, String error) {
        if (!Set.of("COMPLETED", "FAILED", "UNKNOWN").contains(status))
            throw new IllegalArgumentException("invalid tool status");
        boolean active =
                store.fenced(
                        run,
                        () -> {
                            int updated =
                                    db.update(
                                            "UPDATE agent_tool_call SET"
                                                + " status=?,result_json=?,error_code=?,finished_at=?"
                                                + " WHERE call_id=? AND run_id=? AND"
                                                + " execution_epoch=? AND status='STARTED'",
                                            status,
                                            body,
                                            error,
                                            store.now(),
                                            id,
                                            run.id(),
                                            run.epoch());
                            if (updated != 1)
                                throw new IllegalStateException("tool outcome already finalized");
                            store.append(
                                    run.sessionId(),
                                    org.streamagent.proto.ServerEvent.newBuilder()
                                            .setType(
                                                    "tool."
                                                            + status.toLowerCase(
                                                                    java.util.Locale.ROOT))
                                            .setGenerationId(run.id())
                                            .setText(
                                                    store.json(
                                                            Map.of(
                                                                    "call_id", id, "status", status,
                                                                    "error", error))));
                        });
        if (!active) throw new CancellationException("tool result fenced");
    }

    public List<Map<String, Object>> calls(String session, String run) {
        return db.query(
                "SELECT"
                    + " call_id,tool_name,ordinal,attempts,status,arguments_hash,schema_hash,result_json,error_code,created_at,finished_at"
                    + " FROM agent_tool_call WHERE session_id=? AND run_id=? ORDER BY ordinal LIMIT"
                    + " 256",
                (r, i) -> {
                    var row = new LinkedHashMap<String, Object>();
                    for (String key :
                            List.of(
                                    "call_id",
                                    "tool_name",
                                    "status",
                                    "arguments_hash",
                                    "schema_hash",
                                    "result_json",
                                    "error_code")) row.put(key, r.getString(key));
                    row.put("ordinal", r.getInt("ordinal"));
                    row.put("attempts", r.getInt("attempts"));
                    row.put("created_at", r.getLong("created_at"));
                    row.put("finished_at", r.getLong("finished_at"));
                    return row;
                },
                session,
                run);
    }
}
