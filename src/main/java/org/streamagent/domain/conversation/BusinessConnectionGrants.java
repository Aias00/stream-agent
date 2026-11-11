package org.streamagent.domain.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Durable app/resource authorization, independent of deployment-owned credentials. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class BusinessConnectionGrants {
    public record Grant(
            @com.fasterxml.jackson.annotation.JsonProperty(required = true) long revision,
            @com.fasterxml.jackson.annotation.JsonProperty(required = true) boolean enabled,
            Set<String> resources) {
        public Grant {
            if (revision < 0 || resources == null || resources.size() > 64)
                throw new IllegalArgumentException("invalid business grant");
            resources = Set.copyOf(resources);
        }
    }

    private final JdbcTemplate db;
    private final DurableStore store;
    private final ApiAccess access;
    private final BusinessConnectionSettings settings;
    private final TenantGovernance governance;
    private final ObjectMapper json;
    private final AdminAudit audit;

    public BusinessConnectionGrants(
            JdbcTemplate db,
            DurableStore store,
            ApiAccess access,
            BusinessConnectionSettings settings,
            TenantGovernance governance,
            ObjectMapper json,
            AdminAudit audit) {
        this.db = db;
        this.store = store;
        this.access = access;
        this.settings = settings;
        this.governance = governance;
        this.json = json;
        this.audit = audit;
    }

    private Set<String> resources(String value) {
        try {
            return Set.copyOf(
                    json.readValue(
                            value,
                            json.getTypeFactory()
                                    .constructCollectionType(List.class, String.class)));
        } catch (Exception invalid) {
            throw new IllegalStateException("invalid business grant", invalid);
        }
    }

    public Grant save(String client, String id, Grant request, String actor) {
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    if (!access.lockedClient(client).id().equals(client))
                        throw new ApiProblem(404, "APPLICATION_NOT_FOUND");
                    Conversations.identifier(id, 64);
                    var c = request.enabled() ? settings.require(id, client) : null;
                    if (c != null && !c.getResources().containsAll(request.resources()))
                        throw new ApiProblem(403, "BUSINESS_RESOURCE_DENIED");
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_conversation_business_grant WHERE"
                                            + " client_id=? AND connection_id=? FOR UPDATE",
                                    Long.class,
                                    client,
                                    id);
                    long old = rows.isEmpty() ? 0 : rows.getFirst();
                    if (request.revision() != old) throw new ApiProblem(409, "REVISION_CONFLICT");
                    String hash =
                            request.enabled()
                                    ? settings.authority(id)
                                    : db
                                            .queryForList(
                                                    "SELECT authority_hash FROM"
                                                        + " agent_conversation_business_grant WHERE"
                                                        + " client_id=? AND connection_id=?",
                                                    String.class,
                                                    client,
                                                    id)
                                            .stream()
                                            .findFirst()
                                            .orElse("");
                    String encoded;
                    try {
                        encoded = json.writeValueAsString(new TreeSet<>(request.resources()));
                    } catch (Exception invalid) {
                        throw new IllegalArgumentException("invalid grant");
                    }
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_conversation_business_grant(client_id,connection_id,revision,enabled,authority_hash,resources_json)"
                                    + " VALUES(?,?,?,?,?,?)",
                                client,
                                id,
                                old + 1,
                                request.enabled(),
                                hash,
                                encoded);
                    else
                        db.update(
                                "UPDATE agent_conversation_business_grant SET"
                                        + " revision=?,enabled=?,authority_hash=?,resources_json=?"
                                        + " WHERE client_id=? AND connection_id=?",
                                old + 1,
                                request.enabled(),
                                hash,
                                encoded,
                                client,
                                id);
                    if (!rows.isEmpty())
                        for (var row :
                                db.queryForList(
                                        "SELECT session_id,definition_json FROM agent_conversation"
                                                + " WHERE client_id=? AND status='OPEN' ORDER BY"
                                                + " session_id",
                                        client)) {
                            try {
                                if (!json.readValue(
                                                (String) row.get("definition_json"),
                                                Conversations.Definition.class)
                                        .publication()
                                        .features()
                                        .businessConnections()
                                        .contains(id)) continue;
                            } catch (java.io.IOException invalid) {
                                throw new IllegalStateException(
                                        "invalid conversation definition", invalid);
                            }
                            String session = (String) row.get("session_id");
                            store.sessionTransaction(
                                    session,
                                    () -> {
                                        store.cancelForAuthorization(
                                                session, "business_grant_changed");
                                        db.update(
                                                "UPDATE agent_session SET"
                                                    + " connection_epoch=connection_epoch+1,connection_lease_until=0"
                                                    + " WHERE session_id=?",
                                                session);
                                        return null;
                                    });
                        }
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "conversation_business_grant",
                            Map.of(
                                    "connection_id",
                                    id,
                                    "enabled",
                                    request.enabled(),
                                    "revision",
                                    old + 1));
                    return new Grant(old + 1, request.enabled(), request.resources());
                });
    }

    public Map<String, Grant> require(String client, Map<String, String> expected) {
        if (expected.isEmpty()) return Map.of();
        if (expected.size() > 16) throw new ApiProblem(403, "BUSINESS_CONNECTION_DENIED");
        var args = new ArrayList<Object>();
        args.add(client);
        args.addAll(new TreeSet<>(expected.keySet()));
        var rows =
                db.queryForList(
                        "SELECT connection_id,revision,enabled,authority_hash,resources_json FROM"
                                + " agent_conversation_business_grant WHERE client_id=? AND"
                                + " connection_id IN ("
                                + String.join(",", Collections.nCopies(expected.size(), "?"))
                                + ")",
                        args.toArray());
        if (rows.size() != expected.size()) throw new ApiProblem(403, "BUSINESS_CONNECTION_DENIED");
        var result = new HashMap<String, Grant>();
        for (var row : rows) {
            String id = (String) row.get("connection_id");
            if (!Boolean.TRUE.equals(row.get("enabled"))
                    || !expected.get(id).equals(row.get("authority_hash"))
                    || !expected.get(id).equals(settings.authority(id)))
                throw new ApiProblem(403, "BUSINESS_CONNECTION_REVOKED");
            settings.require(id, client);
            result.put(
                    id,
                    new Grant(
                            ((Number) row.get("revision")).longValue(),
                            true,
                            resources((String) row.get("resources_json"))));
        }
        return Map.copyOf(result);
    }

    public void resource(String client, String id, String hash, String resource) {
        if (!require(client, Map.of(id, hash)).get(id).resources().contains(resource))
            throw new ApiProblem(403, "BUSINESS_RESOURCE_DENIED");
    }
}
