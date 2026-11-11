package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.routing.RuleRouter.Target;

import java.util.*;

/** Optional platform-owned fallback. Only fixed no-tool templates may be published here. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
public final class IncidentDerivedAgents {
    private static final String ACTOR = "incident-agent-builder";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final AgentConfiguration agents;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final Set<String> enabledClients;

    public IncidentDerivedAgents(
            JdbcTemplate db,
            ObjectMapper json,
            AgentConfiguration agents,
            ApiAccess access,
            ExecutionDefinitions definitions,
            @Value("${agent.incidents.derived-agent-clients:}") String clients) {
        this.db = db;
        this.json = json;
        this.agents = agents;
        this.access = access;
        this.definitions = definitions;
        enabledClients =
                Arrays.stream(clients.split(","))
                        .map(String::strip)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Called inside the incident transaction, after the Router reports no matching rule. */
    Target select(ApiAccess.Principal caller, String incident, String type) {
        String profile = IncidentAgentDrafts.profile(type);
        if (!enabledClients.contains(caller.clientId()) || profile == null) return null;
        access.requireKey(caller, "tasks:create");
        var client = access.lockedClient(caller.clientId());
        var existing =
                db.queryForList(
                        "SELECT definition_id FROM agent_incident_derived_agent WHERE client_id=?"
                                + " AND task_type=?",
                        String.class,
                        client.id(),
                        profile);
        // Reuse never restores a removed grant or a disabled definition. Router admission checks
        // both again.
        if (!existing.isEmpty()) return new Target(existing.getFirst(), "1");

        String id =
                "incident-auto-" + ApiAccess.hash(client.id() + "\n" + profile).substring(0, 40);
        var manifest = IncidentAgentDrafts.manifest(json, id, profile);
        var execution = definitions.request(manifest.path("execution"));
        var agent =
                access.decode(
                        manifest.path("agent").toString(), AgentConfiguration.Configuration.class);
        var capability =
                access.decode(manifest.path("capability").toString(), ApiAccess.Capability.class);
        agents.create(agent, ACTOR);
        access.register(capability, ACTOR);
        definitions.register(execution, ACTOR);
        String grant = id + "@1";
        var leaves = new HashSet<>(client.grants());
        leaves.add(grant);
        access.save(
                new ApiAccess.Client(
                        client.id(),
                        client.name(),
                        client.environment(),
                        client.enabled(),
                        client.revision(),
                        leaves,
                        client.scopes(),
                        client.maxPending(),
                        client.maxRunning(),
                        client.requestsPerMinute(),
                        client.dailyTokens(),
                        client.maxTaskSeconds()),
                ACTOR);
        var prior = definitions.grants(client.id());
        var executions = new HashSet<>(prior.grants());
        executions.add(grant);
        definitions.saveGrants(client.id(), prior.revision(), executions, ACTOR);
        db.update(
                "INSERT INTO agent_incident_derived_agent VALUES(?,?,?,?,?)",
                client.id(),
                profile,
                id,
                incident,
                System.currentTimeMillis());
        return new Target(id, "1");
    }
}
