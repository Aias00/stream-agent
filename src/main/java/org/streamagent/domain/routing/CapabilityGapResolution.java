package org.streamagent.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.security.SessionSecurity;

import java.util.*;

/** Configuration evidence only. Never changes an Agent, grant, role, or business task. */
@Service
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class CapabilityGapResolution {
    public record Requirements(String capability, String modelBindingId, List<String> tools) {
        public Requirements {
            if (capability == null
                    || capability.isBlank()
                    || capability.length() > 4000
                    || modelBindingId == null
                    || !modelBindingId.matches("(?:@deployment|[A-Za-z0-9_-]{1,64})")
                    || tools == null
                    || tools.size() > 64
                    || tools.stream().anyMatch(t -> t == null || !t.matches("[A-Za-z0-9_-]{1,64}"))
                    || new HashSet<>(tools).size() != tools.size())
                throw new IllegalArgumentException("invalid requirements");
            tools = List.copyOf(tools);
        }
    }

    public record Link(
            long revision, String agentId, long agentRevision, Requirements requirements) {}

    public record Resolve(long revision, long agentRevision) {}

    public record Resolution(
            String agentId, long agentRevision, Requirements requirements, long resolvedAt) {}

    public record Choice(
            String id,
            String name,
            long revision,
            String modelBindingId,
            List<String> tools,
            boolean eligible) {}

    public record View(
            String gapId,
            long revision,
            String status,
            String requirementText,
            String sessionId,
            Resolution resolution,
            boolean usable,
            String reasonCode,
            List<Choice> choices) {}

    public static final class Conflict extends RuntimeException {}

    public static final class Unusable extends RuntimeException {}

    private record Owned(
            String id,
            long revision,
            String status,
            long expiresAt,
            String text,
            String session,
            SessionSecurity.Identity identity) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentToolManagement toolManagement;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ConversationPreflight preflight;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.AgentAcl acl;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CapabilityGaps gaps;
    private final SessionSecurity security;
    private final AgentConfiguration agents;
    private final AdminAudit audit;
    private final ObjectMapper json;

    public CapabilityGapResolution(
            JdbcTemplate db,
            TransactionTemplate tx,
            CapabilityGaps gaps,
            SessionSecurity security,
            AgentConfiguration agents,
            AdminAudit audit,
            ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.gaps = gaps;
        this.security = security;
        this.agents = agents;
        this.audit = audit;
        this.json = json;
    }

    private Owned owned(String id, boolean lock) {
        if (!gaps.enabled()) throw new CapabilityGaps.Disabled();
        if (id == null || !id.matches("[a-f0-9-]{36}"))
            throw new IllegalArgumentException("invalid gap");
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_capability_gap WHERE gap_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        id);
        if (rows.isEmpty()) throw SessionSecurity.denied();
        var r = rows.getFirst();
        SessionSecurity.Identity identity = null;
        if (r.get("owner_identity_json") != null)
            identity = read((String) r.get("owner_identity_json"), SessionSecurity.Identity.class);
        return new Owned(
                id,
                ((Number) r.get("revision")).longValue(),
                (String) r.get("status"),
                ((Number) r.get("expires_at")).longValue(),
                (String) r.get("requirement_text"),
                (String) r.get("session_id"),
                identity);
    }

    private Resolution resolution(String id) {
        var rows =
                db.queryForList("SELECT * FROM agent_capability_gap_resolution WHERE gap_id=?", id);
        if (rows.isEmpty()) return null;
        var r = rows.getFirst();
        return new Resolution(
                (String) r.get("agent_id"),
                ((Number) r.get("agent_revision")).longValue(),
                read((String) r.get("requirements_json"), Requirements.class),
                ((Number) r.get("resolved_at")).longValue());
    }

    private String model(AgentConfiguration.Configuration a) {
        return a.providerBindingId() != null
                ? a.providerBindingId()
                : a.modelBindingId() != null ? a.modelBindingId() : "@deployment";
    }

    private boolean eligible(SessionSecurity.Identity owner, AgentConfiguration.Configuration a) {
        if (owner == null || !a.enabled() || !security.canExecuteAgent(owner, a.id())) return false;
        try {
            agents.preflight(a);
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private boolean dependencies(
            Owned g, AgentConfiguration.Configuration a, Requirements required) {
        var declared = preflight == null ? null : preflight.settings().requirements().get(a.id());
        var refs = new HashSet<String>();
        for (var name : required.tools()) {
            var binding =
                    a.tools().stream()
                            .filter(t -> t.enabled() && t.modelAuthority() && t.name().equals(name))
                            .findFirst();
            if (binding.isEmpty()) return false;
            refs.add(name + "@" + binding.get().version());
        }
        if (declared != null) {
            refs.addAll(declared.tools());
            if (declared.inputSchema() != null) {
                try {
                    new org.streamagent.infrastructure.validation.BoundedJsonSchema(
                                    declared.inputSchema())
                            .parse(
                                    json.createObjectNode()
                                            .put("text", g.text())
                                            .put("channel", "text")
                                            .toString(),
                                    16000);
                } catch (IllegalArgumentException invalid) {
                    return false;
                }
            }
            if (!declared.permissions().isEmpty()) {
                if (acl == null) return false;
                var grants = acl.get(a.id(), "", g.identity().tenant()).permissions();
                for (var permission : declared.permissions())
                    for (var action : permission.actions())
                        if (!org.streamagent.domain.security.AgentAcl.allows(
                                grants, permission.resource(), action)) return false;
            }
        }
        if (refs.isEmpty()) return true;
        if (toolManagement == null) return false;
        var catalog = toolManagement.catalog();
        for (var ref : refs) {
            var bound =
                    a.tools().stream()
                            .filter(t -> t.enabled() && (t.name() + "@" + t.version()).equals(ref))
                            .findFirst();
            if (bound.isEmpty()) return false;
            var entry =
                    catalog.stream()
                            .filter(t -> ref.equals(t.get("name") + "@" + t.get("version")))
                            .findFirst();
            if (entry.isEmpty() || !Boolean.TRUE.equals(entry.get().get("available"))) return false;
            var tool = entry.get();
            // Unknown effect or input-bound adapter scope is unknown, never an invented grant.
            if (!"MODEL".equals(tool.get("executor"))
                    || !Set.of("READ", "WRITE").contains(tool.get("effect"))) return false;
            if (!security.canUseAgentTool(
                    g.identity(),
                    a.id(),
                    (String) tool.get("name"),
                    "WRITE".equals(tool.get("effect")))) return false;
            var authorization = tool.get("authorization");
            if (authorization instanceof Map<?, ?> auth && "RESOURCE_ACL".equals(auth.get("mode")))
                return false;
        }
        return true;
    }

    private boolean usable(Owned g, Resolution r, boolean lock) {
        if (g.expiresAt() <= System.currentTimeMillis() || r == null) return false;
        if (lock) {
            db.queryForList(
                    "SELECT config_id FROM agent_runtime_config WHERE config_id=? FOR UPDATE",
                    r.agentId());
            if (!"@deployment".equals(r.requirements().modelBindingId()))
                db.queryForList(
                        "SELECT config_id FROM agent_execution_catalog WHERE kind='MODEL' AND"
                                + " config_id=? FOR UPDATE",
                        r.requirements().modelBindingId());
        }
        try {
            var a = agents.get(r.agentId());
            agents.validateCapabilityRequirements(a, r.requirements().tools());
            return a.revision() == r.agentRevision()
                    && eligible(g.identity(), a)
                    && model(a).equals(r.requirements().modelBindingId())
                    && a.allowedTools().containsAll(r.requirements().tools())
                    && dependencies(g, a, r.requirements());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private View view(Owned g, SessionSecurity.Identity caller, boolean admin) {
        boolean expired = g.expiresAt() <= System.currentTimeMillis();
        var r = expired ? null : resolution(g.id());
        var choices =
                agents.list().stream()
                        .filter(a -> admin || eligible(caller, a))
                        .map(
                                a ->
                                        new Choice(
                                                a.id(),
                                                a.name(),
                                                a.revision(),
                                                model(a),
                                                a.allowedTools(),
                                                eligible(caller, a)))
                        .toList();
        boolean valid = usable(g, r, false);
        return new View(
                g.id(),
                g.revision(),
                expired ? "EXPIRED" : g.status(),
                expired ? null : g.text(),
                g.session(),
                r,
                valid,
                expired
                        ? "EXPIRED"
                        : g.identity() == null
                                ? "REQUESTER_REVALIDATION_REQUIRED"
                                : r == null
                                        ? "CONFIGURATION_REQUIRED"
                                        : valid
                                                ? "CONFIGURATION_VALID"
                                                : "CONFIGURATION_OR_AUTHORIZATION_CHANGED",
                choices);
    }

    /** Global console admins may inspect requests across tenants; account users cannot. */
    public View adminView(String id) {
        var g = owned(id, false);
        return view(g, g.identity(), true);
    }

    public View accountView(String bearer, String id) {
        var caller = security.accountIdentity(bearer);
        var g = owned(id, false);
        String hash =
                org.streamagent.domain.access.ApiAccess.hash(
                        caller.tenant() + "\n" + caller.user());
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_capability_gap WHERE gap_id=? AND"
                                + " account_hash=?",
                        Integer.class,
                        id,
                        hash)
                != 1) throw SessionSecurity.denied();
        // Current verified identity is used for eligibility; old resolved evidence is rechecked as
        // well.
        var current =
                view(
                        new Owned(
                                g.id(),
                                g.revision(),
                                g.status(),
                                g.expiresAt(),
                                g.text(),
                                g.session(),
                                caller),
                        caller,
                        false);
        if (g.expiresAt() > System.currentTimeMillis()
                && !"RESOLVED".equals(g.status())
                && (g.identity() == null || g.identity().expiresAt() <= System.currentTimeMillis()))
            return new View(
                    current.gapId(),
                    current.revision(),
                    current.status(),
                    current.requirementText(),
                    current.sessionId(),
                    current.resolution(),
                    false,
                    "REQUESTER_REVALIDATION_REQUIRED",
                    current.choices());
        return current;
    }

    private void mutable(Owned g, long revision) {
        if (g.revision() != revision
                || g.expiresAt() <= System.currentTimeMillis()
                || !Set.of("OPEN", "CONFIGURING").contains(g.status())) throw new Conflict();
    }

    public View link(String id, Link input, String actor) {
        Objects.requireNonNull(input);
        Objects.requireNonNull(input.requirements());
        return tx.execute(
                status -> {
                    var g = owned(id, true);
                    if (g.revision() != input.revision()
                            || g.expiresAt() <= System.currentTimeMillis()
                            || !Set.of("OPEN", "CONFIGURING", "RESOLVED").contains(g.status()))
                        throw new Conflict();
                    var a = agents.get(input.agentId());
                    if (a.revision() != input.agentRevision()) throw new Conflict();
                    long now = System.currentTimeMillis();
                    db.update("DELETE FROM agent_capability_gap_resolution WHERE gap_id=?", id);
                    db.update(
                            "INSERT INTO"
                                + " agent_capability_gap_resolution(gap_id,agent_id,agent_revision,requirements_json,linked_at)"
                                + " VALUES(?,?,?,?,?)",
                            id,
                            a.id(),
                            a.revision(),
                            write(input.requirements()),
                            now);
                    db.update(
                            "UPDATE agent_capability_gap SET"
                                    + " status='CONFIGURING',revision=revision+1,updated_at=? WHERE"
                                    + " gap_id=?",
                            now,
                            id);
                    audit.record(
                            actor,
                            "",
                            "",
                            "capability_gap_linked",
                            Map.of(
                                    "gap_id",
                                    id,
                                    "agent_id",
                                    a.id(),
                                    "agent_revision",
                                    a.revision()));
                    return adminView(id);
                });
    }

    public View resolve(String id, Resolve input, String actor) {
        Objects.requireNonNull(input);
        return tx.execute(
                status -> {
                    var g = owned(id, true);
                    mutable(g, input.revision());
                    var r = resolution(id);
                    if (r == null || r.agentRevision() != input.agentRevision())
                        throw new Conflict();
                    if (!usable(g, r, true)) throw new Unusable();
                    long now = System.currentTimeMillis();
                    db.update(
                            "UPDATE agent_capability_gap SET"
                                    + " status='RESOLVED',revision=revision+1,updated_at=? WHERE"
                                    + " gap_id=?",
                            now,
                            id);
                    db.update(
                            "UPDATE agent_capability_gap_resolution SET resolved_at=? WHERE"
                                    + " gap_id=?",
                            now,
                            id);
                    audit.record(
                            actor,
                            g.identity().tenant(),
                            g.identity().user(),
                            "capability_gap_resolved",
                            Map.of(
                                    "gap_id",
                                    id,
                                    "agent_id",
                                    r.agentId(),
                                    "agent_revision",
                                    r.agentRevision()));
                    return adminView(id);
                });
    }

    private <T> T read(String raw, Class<T> type) {
        try {
            return json.readValue(raw, type);
        } catch (Exception invalid) {
            throw new IllegalStateException("invalid stored configuration");
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid configuration");
        }
    }
}
