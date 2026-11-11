package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;

/**
 * SQL-only orchestration. Every planner and member invocation remains an ordinary fenced child Run.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class DynamicWorkflowEngine {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final DurableStore store;
    private final ObjectMapper json;

    @Value("${agent.api.multi-agent-enabled:false}")
    private boolean enabled;

    public DynamicWorkflowEngine(
            JdbcTemplate db,
            ApiAccess access,
            ApiTasks tasks,
            DurableStore store,
            ObjectMapper json) {
        this.db = db;
        this.access = access;
        this.tasks = tasks;
        this.store = store;
        this.json = json;
    }

    private record State(
            String phase, int round, String planner, List<String> batch, String nextPlanner) {
        State {
            batch = batch == null ? List.of() : List.copyOf(batch);
        }
    }

    private record Selected(
            ExecutionDefinitions.Member member, ApiAccess.Definition leaf, JsonNode input) {}

    private static long number(Map<String, Object> row, String name) {
        return ((Number) row.get(name)).longValue();
    }

    private static ApiProblem rejected(String code) {
        return new ApiProblem(422, code);
    }

    private ExecutionDefinitions.Definition definition(Map<String, Object> row) {
        return access.decode(
                (String) row.get("execution_definition_json"),
                ExecutionDefinitions.Definition.class);
    }

    private State state(Map<String, Object> row) {
        try {
            var state = access.decode((String) row.get("runtime_state_json"), State.class);
            if (!Set.of("PLANNER", "DELEGATES").contains(state.phase())
                    || state.round() < 1
                    || state.round() > 8
                    || !("p" + state.round()).equals(state.planner())
                    || state.batch().size() > 4
                    || state.phase().equals("DELEGATES")
                            && (!Objects.equals(state.nextPlanner(), "p" + (state.round() + 1))
                                    || state.batch().isEmpty()))
                throw new IllegalArgumentException();
            return state;
        } catch (RuntimeException invalid) {
            throw rejected("MULTI_AGENT_STATE_INVALID");
        }
    }

    private Map<String, Object> node(List<Map<String, Object>> nodes, String id) {
        return nodes.stream()
                .filter(value -> Objects.equals(id, value.get("node_id")))
                .findFirst()
                .orElseThrow(() -> rejected("MULTI_AGENT_STATE_INVALID"));
    }

    private ObjectNode nodeInput(JsonNode input) {
        var value = json.createObjectNode();
        value.set("input", input);
        return value;
    }

    /** The parent has already reserved the first planner's full frozen run budget. */
    public void initializeLocked(
            String workflowId, ExecutionDefinitions.Definition definition, JsonNode input) {
        var policy = definition.publication().multiAgent();
        var planner = definition.leaf(policy.planner());
        var envelope =
                plannerInput(definition, input, 1, planner.agent().maxRunTokens(), 1, List.of());
        insert(workflowId, "p1", 0, planner, "PLANNER", 1, nodeInput(envelope));
        saveState(workflowId, new State("PLANNER", 1, "p1", List.of(), null));
    }

    /**
     * Caller holds tenant -> client -> parent -> child locks and has refreshed durable child
     * states.
     */
    void advanceLocked(ApiWorkflows host, Map<String, Object> workflow, ApiAccess.Client client) {
        var state = state(workflow);
        String id = (String) workflow.get("workflow_id");
        var nodes = host.nodes(id);
        var planner = node(nodes, state.planner());
        var batch =
                state.phase().equals("DELEGATES")
                        ? state.batch().stream().map(key -> node(nodes, key)).toList()
                        : List.<Map<String, Object>>of();
        // Disabling dispatch must not leave already failed children or their
        // siblings running indefinitely. This projection never consumes a new decision.
        if (state.phase().equals("PLANNER") && failed(planner)) {
            host.terminate(workflow, "FAILED", "MULTI_AGENT_PLANNER_FAILED");
            return;
        }
        if (batch.stream().anyMatch(DynamicWorkflowEngine::failed)) {
            host.terminate(workflow, "FAILED", "CHILD_TASK_FAILED");
            return;
        }
        if (!enabled) return;
        var definition = definition(workflow);
        if ("QUEUED".equals(workflow.get("status")))
            db.update(
                    "UPDATE agent_api_workflow SET"
                        + " status='RUNNING',revision=revision+1,updated_at=? WHERE workflow_id=?",
                    store.now(),
                    id);
        if (state.phase().equals("PLANNER")) {
            switch ((String) planner.get("status")) {
                case "WAITING" -> {
                    if (capacity(client) > 0) {
                        dispatch(id, planner);
                        touch(id);
                    }
                    return;
                }
                case "DISPATCHED" -> {
                    return;
                }
                case "COMPLETED" -> {
                    var decision =
                            DynamicProtocol.decision(
                                    result(planner),
                                    definition.publication().limits().maxParallel());
                    if (decision.action().equals("finish")) {
                        // Projection normally happens before authorization/dispatch. If it was
                        // rejected there, expose a bounded validation error rather than loop.
                        finalResult(definition, decision.result());
                        if (!completeIfReadyLocked(host, workflow))
                            throw rejected("MULTI_AGENT_FINISH_INVALID");
                        return;
                    }
                    delegate(host, workflow, client, definition, state, nodes, decision.calls());
                    return;
                }
                default -> {
                    host.terminate(workflow, "FAILED", "MULTI_AGENT_PLANNER_FAILED");
                    return;
                }
            }
        }
        if (batch.stream().allMatch(value -> "COMPLETED".equals(value.get("status")))) {
            int round = state.round() + 1;
            var next = node(nodes, state.nextPlanner());
            if (!"WAITING".equals(next.get("status")) || next.get("task_id") != null)
                throw rejected("MULTI_AGENT_STATE_INVALID");
            var envelope =
                    plannerInput(
                            definition,
                            access.decode(
                                    (String) workflow.get("execution_input_json"), JsonNode.class),
                            round,
                            number(workflow, "allocated_tokens"),
                            nodes.size(),
                            nodes);
            db.update(
                    "UPDATE agent_api_workflow_node SET plan_json=? WHERE workflow_id=? AND"
                            + " node_id=?",
                    access.encode(nodeInput(envelope)),
                    id,
                    state.nextPlanner());
            saveState(id, new State("PLANNER", round, state.nextPlanner(), List.of(), null));
            if (capacity(client) > 0) tasks.submitWorkflowNode(id, state.nextPlanner(), envelope);
            touch(id);
            return;
        }
        if (dispatchBatch(id, batch, client, definition.publication().limits().maxParallel()))
            touch(id);
    }

    private static boolean failed(Map<String, Object> node) {
        return Set.of("FAILED", "CANCELLED", "EXPIRED", "SKIPPED").contains(node.get("status"));
    }

    /**
     * No new execution: timely valid finish decisions remain projectable after downtime or
     * disablement.
     */
    boolean completeIfReadyLocked(ApiWorkflows host, Map<String, Object> workflow) {
        try {
            var state = state(workflow);
            if (!state.phase().equals("PLANNER")) return false;
            var planner = node(host.nodes((String) workflow.get("workflow_id")), state.planner());
            if (!"COMPLETED".equals(planner.get("status"))) return false;
            var definition = definition(workflow);
            var decision =
                    DynamicProtocol.decision(
                            result(planner), definition.publication().limits().maxParallel());
            if (!decision.action().equals("finish")) return false;
            var result = finalResult(definition, decision.result());
            Long finished =
                    db.queryForObject(
                            "SELECT r.finished_at FROM agent_api_task t JOIN agent_run r ON"
                                + " r.run_id=t.run_id WHERE t.task_id=? AND r.status='COMPLETED'"
                                + " AND t.result_status='VALIDATED' FOR UPDATE",
                            Long.class,
                            planner.get("task_id"));
            if (finished == null || finished <= 0 || finished > number(workflow, "deadline"))
                return false;
            db.update(
                    "UPDATE agent_api_workflow SET"
                        + " status='COMPLETED',result_node=?,result_json=?,revision=revision+1,updated_at=?,finished_at=?"
                        + " WHERE workflow_id=?",
                    state.planner(),
                    access.encode(result),
                    store.now(),
                    finished,
                    workflow.get("workflow_id"));
            host.terminalObservation(workflow, "COMPLETED", null);
            return true;
        } catch (ApiProblem | IllegalArgumentException invalid) {
            return false;
        }
    }

    private JsonNode finalResult(ExecutionDefinitions.Definition definition, JsonNode value) {
        try {
            return new BoundedJsonSchema(definition.publication().resultSchema())
                    .parse(value == null ? null : value.toString(), 65536);
        } catch (IllegalArgumentException invalid) {
            throw rejected("MULTI_AGENT_RESULT_SCHEMA_INVALID");
        }
    }

    private void delegate(
            ApiWorkflows host,
            Map<String, Object> workflow,
            ApiAccess.Client client,
            ExecutionDefinitions.Definition definition,
            State state,
            List<Map<String, Object>> nodes,
            List<DynamicProtocol.Call> calls) {
        var policy = definition.publication().multiAgent();
        var limits = definition.publication().limits();
        if (state.round() >= policy.maxRounds()) throw rejected("MULTI_AGENT_ROUND_LIMIT");
        if ((long) nodes.size() + calls.size() + 1 > limits.maxSteps())
            throw rejected("MULTI_AGENT_STEP_LIMIT");
        var selected = new ArrayList<Selected>();
        var planner = definition.leaf(policy.planner());
        long additional = planner.agent().maxRunTokens();
        for (var call : calls) {
            var member =
                    policy.members().stream()
                            .filter(value -> value.name().equals(call.member()))
                            .findFirst()
                            .orElseThrow(() -> rejected("MULTI_AGENT_MEMBER_DENIED"));
            var leaf = definition.leaf(member.capability());
            var input = call.input();
            try {
                new BoundedJsonSchema(leaf.capability().inputSchema())
                        .parse(input.toString(), 16000);
            } catch (IllegalArgumentException invalid) {
                throw rejected("MULTI_AGENT_MEMBER_INPUT_INVALID");
            }
            additional = Math.addExact(additional, leaf.agent().maxRunTokens());
            selected.add(new Selected(member, leaf, input));
        }
        long allocated = Math.addExact(number(workflow, "allocated_tokens"), additional);
        if (host.tokenBudgetEnforced(client.id())
                && (allocated > limits.maxTokens() || allocated > number(workflow, "max_tokens")))
            throw rejected("MULTI_AGENT_TOKEN_LIMIT");
        String id = (String) workflow.get("workflow_id");
        int ordinal =
                nodes.stream()
                                .mapToInt(value -> ((Number) value.get("ordinal")).intValue())
                                .max()
                                .orElse(-1)
                        + 1;
        var batch = new ArrayList<String>();
        int index = 0;
        for (var selection : selected) {
            String node = "d" + state.round() + "_" + (++index);
            var data = nodeInput(selection.input());
            data.put("member", selection.member().name());
            insert(id, node, ordinal++, selection.leaf(), "DELEGATE", state.round(), data);
            batch.add(node);
        }
        String next = "p" + (state.round() + 1);
        // Reserve a real next-planner node now, so successful delegates can never
        // consume the last available budget or step slot needed to interpret them.
        insert(id, next, ordinal, planner, "PLANNER", state.round() + 1, json.createObjectNode());
        long ceiling =
                host.tokenBudgetEnforced(client.id())
                        ? number(workflow, "max_tokens")
                        : Math.max(number(workflow, "max_tokens"), allocated);
        db.update(
                "UPDATE agent_api_workflow SET allocated_tokens=?,max_tokens=? WHERE workflow_id=?",
                allocated,
                ceiling,
                id);
        saveState(id, new State("DELEGATES", state.round(), state.planner(), batch, next));
        var created = host.nodes(id);
        dispatchBatch(
                id,
                batch.stream().map(key -> node(created, key)).toList(),
                client,
                limits.maxParallel());
        touch(id);
    }

    private int capacity(ApiAccess.Client client) {
        int active =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task t JOIN agent_run r ON"
                                + " r.run_id=t.run_id WHERE t.client_id=? AND r.status IN"
                                + " ('CREATED','RUNNING')",
                        Integer.class,
                        client.id());
        return Math.max(0, client.maxPending() - active);
    }

    private boolean dispatchBatch(
            String id, List<Map<String, Object>> batch, ApiAccess.Client client, int maxParallel) {
        int available =
                Math.min(
                        capacity(client),
                        maxParallel
                                - (int)
                                        batch.stream()
                                                .filter(
                                                        value ->
                                                                "DISPATCHED"
                                                                        .equals(
                                                                                value.get(
                                                                                        "status")))
                                                .count());
        boolean changed = false;
        for (var node : batch)
            if (available > 0 && "WAITING".equals(node.get("status"))) {
                dispatch(id, node);
                available--;
                changed = true;
            }
        return changed;
    }

    private void dispatch(String workflow, Map<String, Object> node) {
        var data = access.decode((String) node.get("plan_json"), JsonNode.class);
        var input = data.get("input");
        if (input == null || !input.isObject()) throw rejected("MULTI_AGENT_STATE_INVALID");
        tasks.submitWorkflowNode(workflow, (String) node.get("node_id"), input);
    }

    private JsonNode result(Map<String, Object> node) {
        if (node.get("task_id") == null) throw rejected("MULTI_AGENT_STATE_INVALID");
        var rows =
                db.queryForList(
                        "SELECT result_json FROM agent_api_task WHERE task_id=? AND"
                                + " result_status='VALIDATED' FOR UPDATE",
                        String.class,
                        node.get("task_id"));
        if (rows.isEmpty()) throw rejected("MULTI_AGENT_STATE_INVALID");
        return access.decode(rows.getFirst(), JsonNode.class);
    }

    private JsonNode plannerInput(
            ExecutionDefinitions.Definition definition,
            JsonNode input,
            int round,
            long allocated,
            int count,
            List<Map<String, Object>> nodes) {
        var publication = definition.publication();
        var policy = publication.multiAgent();
        var limits = publication.limits();
        var envelope = json.createObjectNode();
        envelope.set("input", input.deepCopy());
        envelope.set("result_schema", publication.resultSchema());
        var members = envelope.putArray("members");
        var observations = envelope.putArray("observations");
        envelope.put("round", round);
        envelope.put("max_rounds", policy.maxRounds());
        envelope.put("remaining_steps", limits.maxSteps() - count);
        envelope.put(
                "remaining_tokens",
                tokenBudgetPolicy != null && tokenBudgetPolicy.observeAll()
                        ? 10000000
                        : Math.max(0, limits.maxTokens() - allocated));
        envelope.put("max_parallel", limits.maxParallel());
        DynamicProtocol.requireContextBudget(envelope);
        for (var member : policy.members()) {
            var leaf = definition.leaf(member.capability());
            var description = members.addObject();
            description.put("name", member.name());
            description.put("description", member.description());
            description.set("input_schema", leaf.capability().inputSchema());
            description.put("max_tokens", leaf.agent().maxRunTokens());
            DynamicProtocol.requireContextBudget(envelope);
        }
        for (var node : nodes)
            if ("DELEGATE".equals(node.get("node_kind"))
                    && "COMPLETED".equals(node.get("status"))) {
                var data = access.decode((String) node.get("plan_json"), JsonNode.class);
                String name = data.path("member").asText();
                var member =
                        policy.members().stream()
                                .filter(value -> value.name().equals(name))
                                .findFirst()
                                .orElseThrow(() -> rejected("MULTI_AGENT_STATE_INVALID"));
                var selected = result(node).at(member.resultPointer());
                if (selected.isMissingNode())
                    throw rejected("MULTI_AGENT_RESULT_POINTER_NOT_FOUND");
                var observation = observations.addObject();
                observation.put("step", (String) node.get("node_id"));
                observation.put("member", name);
                observation.set("result", selected.deepCopy());
                DynamicProtocol.requireContextBudget(envelope);
            }
        return DynamicProtocol.input(envelope);
    }

    private void insert(
            String workflow,
            String node,
            int ordinal,
            ApiAccess.Definition leaf,
            String kind,
            int round,
            JsonNode plan) {
        db.update(
                "INSERT INTO"
                    + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,node_kind,round_no)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                workflow,
                node,
                ordinal,
                access.encode(plan),
                access.encode(leaf),
                leaf.agent().maxRunTokens(),
                kind,
                round);
    }

    private void saveState(String id, State state) {
        db.update(
                "UPDATE agent_api_workflow SET runtime_state_json=? WHERE workflow_id=?",
                access.encode(state),
                id);
    }

    private void touch(String id) {
        db.update(
                "UPDATE agent_api_workflow SET revision=revision+1,updated_at=? WHERE"
                        + " workflow_id=?",
                store.now(),
                id);
    }
}
