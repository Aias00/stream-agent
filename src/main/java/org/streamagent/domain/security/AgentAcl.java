package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;

/** Direct, exact-match grants to an Agent. No role hierarchy, expressions, or wildcard matching. */
@Service
public final class AgentAcl {
    public record Permission(String resource, Set<String> actions) {
        public Permission {
            if (resource == null
                    || !resource.matches("[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,255}")
                    || actions == null
                    || actions.isEmpty()
                    || actions.size() > 64
                    || actions.stream()
                            .anyMatch(a -> !a.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")))
                throw new IllegalArgumentException("invalid ACL permission");
            actions = Collections.unmodifiableSet(new TreeSet<>(actions));
        }
    }

    public record Policy(
            String agentId,
            String clientId,
            String businessTenant,
            long revision,
            List<Permission> permissions) {
        public Policy {
            AgentConfiguration.validateId(agentId);
            if (clientId == null
                    || !clientId.matches("[A-Za-z0-9_-]{0,64}")
                    || businessTenant == null
                    || !businessTenant.matches("[A-Za-z0-9._:@/-]{0,128}")
                    || revision < 0
                    || revision == Long.MAX_VALUE
                    || permissions == null
                    || permissions.size() > 256)
                throw new IllegalArgumentException("invalid ACL policy");
            permissions = List.copyOf(permissions);
            if (permissions.stream().map(Permission::resource).distinct().count()
                    != permissions.size())
                throw new IllegalArgumentException("duplicate ACL resource");
        }
    }

    public record Snapshot(
            String agentId,
            String clientId,
            String businessTenant,
            List<Permission> permissions,
            Set<String> tools,
            String catalogHash) {
        public Snapshot {
            permissions = List.copyOf(permissions);
            tools = Set.copyOf(tools);
        }
    }

    public static final class Denied extends IllegalArgumentException {
        public Denied() {
            super("AGENT_PERMISSION_DENIED");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.access.DeliveryToolCatalog catalog;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final AgentConfiguration agents;
    private final AdminAudit audit;

    public AgentAcl(
            JdbcTemplate db,
            ObjectMapper json,
            TransactionTemplate tx,
            AgentConfiguration agents,
            AdminAudit audit) {
        this.db = db;
        this.json = json;
        this.tx = tx;
        this.agents = agents;
        this.audit = audit;
    }

    public Policy get(String agent, String client, String tenant) {
        new Policy(agent, client, tenant, 0, List.of());
        if (!agents.get(agent).id().equals(agent)) throw new AgentConfiguration.Missing();
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_acl_policy WHERE scope_id=?",
                        String.class,
                        scope(agent, client, tenant));
        return rows.isEmpty()
                ? new Policy(agent, client, tenant, 0, List.of())
                : decode(rows.getFirst(), Policy.class);
    }

    public List<Policy> scopes(String agent) {
        agents.get(agent);
        return db
                .queryForList(
                        "SELECT definition_json FROM agent_acl_policy WHERE agent_id=? ORDER BY"
                                + " client_id,business_tenant LIMIT 100",
                        String.class,
                        agent)
                .stream()
                .map(s -> decode(s, Policy.class))
                .filter(p -> p.agentId().equals(agent))
                .toList();
    }

    public Policy save(String agent, Policy input, String actor) {
        try {
            return tx.execute(
                    status -> {
                        if (!agent.equals(input.agentId()))
                            throw new IllegalArgumentException("agent mismatch");
                        // Same lock as Agent edits and legacy configuration import; independent
                        // scopes cannot lose updates.
                        db.queryForList(
                                "SELECT config_id FROM agent_runtime_config WHERE config_id=? FOR"
                                        + " UPDATE",
                                agent);
                        if (!agents.get(agent).id().equals(agent))
                            throw new AgentConfiguration.Missing();
                        if (!input.clientId().isEmpty()
                                && !db.queryForList(
                                                "SELECT client_id FROM agent_api_client WHERE"
                                                        + " client_id=?",
                                                String.class,
                                                input.clientId())
                                        .contains(input.clientId()))
                            throw new IllegalArgumentException("unknown application");
                        var rows =
                                db.queryForList(
                                        "SELECT revision FROM agent_acl_policy WHERE scope_id=? FOR"
                                                + " UPDATE",
                                        Long.class,
                                        scope(agent, input.clientId(), input.businessTenant()));
                        long revision = rows.isEmpty() ? 0 : rows.getFirst();
                        if (revision != input.revision()) throw new AgentConfiguration.Conflict();
                        var saved =
                                new Policy(
                                        agent,
                                        input.clientId(),
                                        input.businessTenant(),
                                        revision + 1,
                                        input.permissions());
                        long now = DatabaseClock.now(db);
                        if (rows.isEmpty())
                            db.update(
                                    "INSERT INTO agent_acl_policy VALUES(?,?,?,?,?,?,?)",
                                    scope(agent, saved.clientId(), saved.businessTenant()),
                                    agent,
                                    saved.clientId(),
                                    saved.businessTenant(),
                                    saved.revision(),
                                    encode(saved),
                                    now);
                        else
                            db.update(
                                    "UPDATE agent_acl_policy SET"
                                            + " revision=?,definition_json=?,updated_at=? WHERE"
                                            + " scope_id=?",
                                    saved.revision(),
                                    encode(saved),
                                    now,
                                    scope(agent, saved.clientId(), saved.businessTenant()));
                        audit.record(
                                actor,
                                "",
                                "",
                                "agent_acl_updated",
                                Map.of(
                                        "agent_id",
                                        agent,
                                        "client_id",
                                        saved.clientId(),
                                        "business_tenant",
                                        saved.businessTenant(),
                                        "revision",
                                        saved.revision(),
                                        "resource_count",
                                        saved.permissions().size()));
                        return saved;
                    });
        } catch (org.springframework.dao.DuplicateKeyException conflict) {
            throw new AgentConfiguration.Conflict();
        }
    }

    /**
     * Called inside the Run acceptance transaction, before a Worker can observe it. Missing ACL
     * freezes deny.
     */
    public void freeze(String run, String session) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("ACL snapshot requires acceptance transaction");
        var owner =
                db.queryForMap(
                        "SELECT agent_id,tenant_id FROM agent_session WHERE session_id=?", session);
        String agent = (String) owner.get("agent_id"),
                client = "",
                tenant = (String) owner.get("tenant_id");
        var scopes =
                db.queryForList(
                        "SELECT client_id,business_tenant FROM agent_api_session_scope WHERE"
                                + " session_id=?",
                        session);
        if (!scopes.isEmpty()) {
            client = (String) scopes.getFirst().get("client_id");
            tenant = (String) scopes.getFirst().get("business_tenant");
        } else {
            var api =
                    db.queryForList(
                            "SELECT client_id FROM agent_api_task WHERE session_id=?",
                            String.class,
                            session);
            if (!api.isEmpty()) {
                client = api.getFirst();
                tenant = "";
            } else {
                var conversation =
                        db.queryForList(
                                "SELECT client_id,business_tenant FROM agent_conversation WHERE"
                                        + " session_id=?",
                                session);
                if (!conversation.isEmpty()) {
                    client = (String) conversation.getFirst().get("client_id");
                    tenant = (String) conversation.getFirst().get("business_tenant");
                }
            }
        }
        var snapshot = capture(agent, client, tenant == null ? "" : tenant);
        var ceilings =
                db.queryForList(
                        "SELECT workflow_id FROM agent_session_acl_ceiling WHERE session_id=?",
                        String.class,
                        session);
        if (!ceilings.isEmpty()) {
            var rows =
                    db.queryForList(
                            "SELECT definition_json FROM agent_workflow_acl WHERE workflow_id=? AND"
                                    + " agent_hash=?",
                            String.class,
                            ceilings.getFirst(),
                            org.streamagent.domain.access.ApiAccess.hash(agent));
            if (rows.isEmpty()) throw new Denied();
            var parent = decode(rows.getFirst(), Snapshot.class);
            if (!parent.agentId().equals(agent)
                    || !parent.clientId().equals(snapshot.clientId())
                    || !parent.businessTenant().equals(snapshot.businessTenant()))
                throw new Denied();
            var tools = new HashSet<>(snapshot.tools());
            tools.retainAll(parent.tools());
            snapshot =
                    new Snapshot(
                            agent,
                            snapshot.clientId(),
                            snapshot.businessTenant(),
                            intersect(snapshot.permissions(), parent.permissions()),
                            tools,
                            parent.catalogHash());
        }
        db.update("INSERT INTO agent_run_acl VALUES(?,?)", run, encode(snapshot));
    }

    private Snapshot capture(String agent, String client, String tenant) {
        var policy = get(agent, client, tenant);
        var configured = agents.get(agent);
        var tools =
                configured.tools().stream()
                        .filter(t -> t.enabled())
                        .map(t -> t.name() + "@" + t.version())
                        .collect(java.util.stream.Collectors.toSet());
        return new Snapshot(
                agent,
                client,
                tenant,
                policy.permissions(),
                tools,
                catalog == null ? "" : catalog.hash());
    }

    public void freezeWorkflow(
            String workflow, String client, String tenant, Collection<String> members) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("workflow ACL requires acceptance transaction");
        if (members.isEmpty() || members.size() > 512)
            throw new IllegalArgumentException("invalid workflow membership");
        for (String agent : new TreeSet<>(members))
            db.update(
                    "INSERT INTO agent_workflow_acl VALUES(?,?,?,?)",
                    workflow,
                    agent,
                    org.streamagent.domain.access.ApiAccess.hash(agent),
                    encode(capture(agent, client, tenant)));
    }

    public void bindWorkflow(String workflow, String session) {
        db.update("INSERT INTO agent_session_acl_ceiling VALUES(?,?)", session, workflow);
    }

    private static List<Permission> intersect(List<Permission> first, List<Permission> ceiling) {
        var result = new ArrayList<Permission>();
        for (var permission : first) {
            var actions = new TreeSet<>(permission.actions());
            var allowed = new HashSet<String>();
            ceiling.stream()
                    .filter(p -> p.resource().equals(permission.resource()))
                    .forEach(p -> allowed.addAll(p.actions()));
            actions.retainAll(allowed);
            if (!actions.isEmpty()) result.add(new Permission(permission.resource(), actions));
        }
        return List.copyOf(result);
    }

    public boolean frozen(String run) {
        return run != null
                && db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run_acl WHERE run_id=?",
                                Integer.class,
                                run)
                        == 1;
    }

    public String catalogHash(String run) {
        return decode(
                        db.queryForObject(
                                "SELECT definition_json FROM agent_run_acl WHERE run_id=?",
                                String.class,
                                run),
                        Snapshot.class)
                .catalogHash();
    }

    private Snapshot snapshot(String run) {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_run_acl WHERE run_id=?",
                        String.class,
                        run);
        if (rows.isEmpty()) throw new Denied();
        return decode(rows.getFirst(), Snapshot.class);
    }

    public void requireTool(String run, String toolRef) {
        var frozen = snapshot(run);
        var current = agents.get(frozen.agentId());
        if (!current.enabled()
                || !frozen.tools().contains(toolRef)
                || current.tools().stream()
                        .noneMatch(
                                t -> t.enabled() && (t.name() + "@" + t.version()).equals(toolRef)))
            throw new Denied();
    }

    public void requireResource(String run, String resource, String action) {
        var frozen = snapshot(run);
        if (!agents.get(frozen.agentId()).enabled()
                || !allows(frozen.permissions(), resource, action)
                || !allows(
                        get(frozen.agentId(), frozen.clientId(), frozen.businessTenant())
                                .permissions(),
                        resource,
                        action)) throw new Denied();
    }

    public boolean allowsResource(String run, String resource, String action) {
        try {
            requireResource(run, resource, action);
            return true;
        } catch (Denied denied) {
            return false;
        }
    }

    public void require(String run, String toolRef, String resource, String action) {
        requireTool(run, toolRef);
        requireResource(run, resource, action);
    }

    public void beginReadSet(
            org.streamagent.infrastructure.persistence.DurableStore.Run run, String owner) {
        writeReadSet(run, owner, List.of(), true);
    }

    public void recordReads(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String owner,
            Collection<String> resources) {
        if (resources.isEmpty()) return;
        var reads =
                resources.stream()
                        .distinct()
                        .map(resource -> new Permission(resource, Set.of("read")))
                        .toList();
        writeReadSet(run, owner, reads, false);
    }

    public void recordAccess(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String owner,
            List<Permission> permissions) {
        if (!permissions.isEmpty()) writeReadSet(run, owner, permissions, false);
    }

    private void writeReadSet(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String owner,
            List<Permission> reads,
            boolean reset) {
        if (owner == null || !owner.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid resource read owner");
        tx.executeWithoutResult(
                status -> {
                    var running =
                            db.queryForList(
                                    "SELECT execution_epoch,status,lease_until FROM agent_run WHERE"
                                            + " run_id=? FOR UPDATE",
                                    run.id());
                    if (running.isEmpty()
                            || ((Number) running.getFirst().get("execution_epoch")).longValue()
                                    != run.epoch()
                            || !"RUNNING".equals(running.getFirst().get("status"))
                            || ((Number) running.getFirst().get("lease_until")).longValue()
                                    <= DatabaseClock.now(db))
                        throw new java.util.concurrent.CancellationException(
                                "resource provenance fenced");
                    for (var read : reads)
                        for (String action : read.actions())
                            requireResource(run.id(), read.resource(), action);
                    var rows =
                            db.queryForList(
                                    "SELECT definition_json FROM agent_acl_readset WHERE run_id=?"
                                            + " AND owner_id=? FOR UPDATE",
                                    String.class,
                                    run.id(),
                                    owner);
                    var merged = new TreeMap<String, Permission>();
                    if (!reset && !rows.isEmpty())
                        readSet(rows.getFirst()).forEach(p -> merged.put(p.resource(), p));
                    reads.forEach(p -> merged.put(p.resource(), p));
                    if (merged.size() > 256)
                        throw new IllegalArgumentException("resource provenance capacity exceeded");
                    String value = encode(List.copyOf(merged.values()));
                    if (rows.isEmpty()
                            && db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_acl_readset WHERE run_id=?",
                                            Integer.class,
                                            run.id())
                                    >= 257)
                        throw new IllegalArgumentException("too many resource read owners");
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO agent_acl_readset VALUES(?,?,?)",
                                run.id(),
                                owner,
                                value);
                    else
                        db.update(
                                "UPDATE agent_acl_readset SET definition_json=? WHERE run_id=? AND"
                                        + " owner_id=?",
                                value,
                                run.id(),
                                owner);
                });
    }

    private List<Permission> readSet(String value) {
        try {
            return json.readerForListOf(Permission.class).readValue(value);
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("invalid resource provenance", invalid);
        }
    }

    public void requireReads(String run, String owner, boolean required) {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_acl_readset WHERE run_id=? AND"
                                + " owner_id=?",
                        String.class,
                        run,
                        owner);
        if (rows.isEmpty()) {
            if (required) throw new Denied();
            return;
        }
        requirePermissionSet(run, readSet(rows.getFirst()));
    }

    public void requireAllReads(String run) {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_acl_readset WHERE run_id=?",
                        String.class,
                        run);
        if (rows.isEmpty()) return;
        var reads = new ArrayList<Permission>();
        rows.forEach(value -> reads.addAll(readSet(value)));
        requirePermissionSet(run, reads);
    }

    private void requirePermissionSet(String run, List<Permission> reads) {
        if (reads.isEmpty()) return;
        var frozen = snapshot(run);
        if (!agents.get(frozen.agentId()).enabled()) throw new Denied();
        var current =
                get(frozen.agentId(), frozen.clientId(), frozen.businessTenant()).permissions();
        for (var read : reads)
            for (String action : read.actions())
                if (!allows(frozen.permissions(), read.resource(), action)
                        || !allows(current, read.resource(), action)) throw new Denied();
    }

    public static boolean allows(List<Permission> grants, String resource, String action) {
        return grants.stream()
                .anyMatch(p -> p.resource().equals(resource) && p.actions().contains(action));
    }

    private static String scope(String agent, String client, String tenant) {
        return org.streamagent.domain.access.ApiAccess.hash(
                agent.length()
                        + ":"
                        + agent
                        + client.length()
                        + ":"
                        + client
                        + tenant.length()
                        + ":"
                        + tenant);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (Exception invalid) {
            throw new IllegalStateException("invalid stored ACL", invalid);
        }
    }
}
