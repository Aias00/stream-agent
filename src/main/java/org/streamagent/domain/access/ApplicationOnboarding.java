package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;

/**
 * Provision existing published execution contracts. Never publishes Agents, grants resource ACL or
 * issues keys.
 */
@Service
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
public class ApplicationOnboarding {
    public record Limits(
            int maxPending,
            int maxRunning,
            int requestsPerMinute,
            long dailyTokens,
            int maxTaskSeconds) {}

    public record Request(
            String id,
            String name,
            String environment,
            String capabilityId,
            String capabilityVersion,
            JsonNode input,
            Limits limits) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final ObjectMapper json;

    public ApplicationOnboarding(
            JdbcTemplate db,
            TransactionTemplate tx,
            ApiAccess access,
            ExecutionDefinitions definitions,
            ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.access = access;
        this.definitions = definitions;
        this.json = json;
    }

    public static final Set<String> SCOPES =
            Set.of("tasks:create", "tasks:read", "tasks:cancel", "capabilities:read");

    public Limits defaults() {
        return new Limits(16, 4, 60, 1000000, 120);
    }

    private record Plan(
            ApiAccess.Client client,
            ExecutionDefinitions.Definition definition,
            Set<String> executions,
            String fingerprint) {}

    private Plan plan(Request request) {
        if (request == null
                || request.id() == null
                || !request.id().matches("[a-z][a-z0-9_-]{0,63}"))
            throw new ApiProblem(400, "INVALID_CLIENT_ID");
        var definition =
                definitions.definition(request.capabilityId(), request.capabilityVersion(), true);
        if (request.input() == null) throw new ApiProblem(400, "INPUT_REQUIRED");
        try {
            new BoundedJsonSchema(definition.publication().inputSchema())
                    .parse(request.input().toString(), 16000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "ONBOARDING_INPUT_INVALID");
        }
        var leaves = new TreeMap<String, ApiAccess.Definition>();
        var executions = new TreeSet<String>();
        collect(definition, leaves, executions);
        for (var leaf : leaves.values()) {
            var current =
                    access.definition(leaf.capability().id(), leaf.capability().version(), true);
            if (!access.encode(current).equals(access.encode(leaf)))
                throw new ApiProblem(409, "EXECUTION_SNAPSHOT_MISMATCH");
            if (leaf.capability().retrievalProfile() != null
                    && !request.id().equals(leaf.capability().retrievalProfile().clientId()))
                throw new ApiProblem(409, "ONBOARDING_RETRIEVAL_OWNER_MISMATCH");
        }
        if (leaves.size() > 64 || executions.size() > 64)
            throw new ApiProblem(400, "ONBOARDING_GRANT_LIMIT");
        var d = defaults();
        var l =
                request.limits() == null
                        ? new Limits(
                                d.maxPending(),
                                d.maxRunning(),
                                d.requestsPerMinute(),
                                d.dailyTokens(),
                                Math.max(
                                        d.maxTaskSeconds(),
                                        definition.publication().limits().deadlineSeconds()))
                        : request.limits();
        if (l.maxTaskSeconds() < definition.publication().limits().deadlineSeconds())
            throw new ApiProblem(400, "ONBOARDING_DEADLINE_TOO_SHORT");
        var client =
                new ApiAccess.Client(
                        request.id(),
                        request.name(),
                        request.environment(),
                        true,
                        0,
                        leaves.keySet(),
                        SCOPES,
                        l.maxPending(),
                        l.maxRunning(),
                        l.requestsPerMinute(),
                        l.dailyTokens(),
                        l.maxTaskSeconds());
        String fingerprint =
                ApiAccess.hash(
                        access.encode(
                                        List.of(
                                                client.id(),
                                                client.name(),
                                                client.environment(),
                                                client.maxPending(),
                                                client.maxRunning(),
                                                client.requestsPerMinute(),
                                                client.dailyTokens(),
                                                client.maxTaskSeconds(),
                                                new TreeSet<>(client.scopes()),
                                                new TreeSet<>(client.grants())))
                                + "\n"
                                + definition.definitionHash()
                                + "\n"
                                + String.join(",", executions));
        return new Plan(client, definition, Set.copyOf(executions), fingerprint);
    }

    private void collect(
            ExecutionDefinitions.Definition definition,
            Map<String, ApiAccess.Definition> leaves,
            Set<String> executions) {
        var p = definition.publication();
        if (!executions.add(p.id() + "@" + p.version())) return;
        var active = definitions.definition(p.id(), p.version(), true);
        if (!active.definitionHash().equals(definition.definitionHash()))
            throw new ApiProblem(409, "EXECUTION_SNAPSHOT_MISMATCH");
        definition
                .leaves()
                .forEach(
                        leaf -> {
                            var old =
                                    leaves.putIfAbsent(
                                            leaf.ref().id() + "@" + leaf.ref().version(),
                                            leaf.definition());
                            if (old != null
                                    && !access.encode(old).equals(access.encode(leaf.definition())))
                                throw new ApiProblem(409, "EXECUTION_SNAPSHOT_MISMATCH");
                        });
        if (definition.compiled() != null)
            definition
                    .compiled()
                    .frozenSubflows()
                    .forEach(child -> collect(child.definition(), leaves, executions));
    }

    private Map<String, Object> view(Plan plan, ApiAccess.Client client, boolean replay) {
        return Map.of(
                "client",
                client,
                "capabilityId",
                plan.definition().publication().id(),
                "capabilityVersion",
                plan.definition().publication().version(),
                "mode",
                plan.definition().publication().mode(),
                "executionGrants",
                plan.executions(),
                "leafGrants",
                plan.client().grants(),
                "scopes",
                SCOPES,
                "replayed",
                replay,
                "checks",
                List.of("已发布版本及依赖启用", "输入符合 Schema", "仅授权选定版本与必要依赖"),
                "notes",
                List.of("未调用模型或业务工具", "工具资源 ACL、业务身份及运行时可用性仍按原执行协议检查", "API Key 需在下一步显式签发"));
    }

    public Map<String, Object> preview(Request request) {
        var plan = plan(request);
        return view(plan, plan.client(), false);
    }

    public Map<String, Object> provision(Request request, String actor) {
        return tx.execute(
                status -> {
                    var plan = plan(request);
                    var c = plan.client();
                    var receipts =
                            db.queryForList(
                                    "SELECT request_hash FROM agent_application_onboarding WHERE"
                                            + " client_id=? FOR UPDATE",
                                    String.class,
                                    c.id());
                    if (!receipts.isEmpty()) {
                        if (!receipts.getFirst().equals(plan.fingerprint()))
                            throw new ApiProblem(409, "ONBOARDING_CONFLICT");
                        var current = access.client(c.id());
                        var grants = definitions.grants(c.id());
                        var normalized =
                                new ApiAccess.Client(
                                        current.id(),
                                        current.name(),
                                        current.environment(),
                                        current.enabled(),
                                        0,
                                        current.grants(),
                                        current.scopes(),
                                        current.maxPending(),
                                        current.maxRunning(),
                                        current.requestsPerMinute(),
                                        current.dailyTokens(),
                                        current.maxTaskSeconds());
                        if (!normalized.equals(c) || !grants.grants().equals(plan.executions()))
                            throw new ApiProblem(409, "ONBOARDING_APPLICATION_CHANGED");
                        definitions.requireActive(current, plan.definition());
                        return view(plan, current, true);
                    }
                    if (!db.queryForList(
                                    "SELECT client_id FROM agent_api_client WHERE client_id=?",
                                    String.class,
                                    c.id())
                            .isEmpty()) throw new ApiProblem(409, "ONBOARDING_CLIENT_EXISTS");
                    var saved = access.save(c, actor);
                    definitions.saveGrants(saved.id(), 0, plan.executions(), actor);
                    definitions.requireActive(saved, plan.definition());
                    db.update(
                            "INSERT INTO"
                                + " agent_application_onboarding(client_id,request_hash,created_at)"
                                + " VALUES(?,?,?)",
                            saved.id(),
                            plan.fingerprint(),
                            System.currentTimeMillis());
                    return view(plan, saved, false);
                });
    }
}
