package org.streamagent.domain.routing;

import com.fasterxml.jackson.databind.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.security.*;

import java.util.*;

/**
 * Native CHAT admission only. Declared requirements, not inferred promises of semantic task
 * success.
 */
@Service
public class ConversationPreflight {
    public record Requirements(
            List<String> tools, List<AgentAcl.Permission> permissions, JsonNode inputSchema) {
        public Requirements(List<String> tools, List<AgentAcl.Permission> permissions) {
            this(tools, permissions, null);
        }

        public Requirements {
            if (inputSchema != null && inputSchema.isNull()) inputSchema = null;
            if (inputSchema != null) {
                new org.streamagent.infrastructure.validation.BoundedJsonSchema(inputSchema);
                inputSchema = inputSchema.deepCopy();
            }
            tools = tools == null ? List.of() : List.copyOf(tools);
            permissions = permissions == null ? List.of() : List.copyOf(permissions);
            if (tools.size() > 64
                    || permissions.size() > 64
                    || tools.stream()
                            .anyMatch(t -> !t.matches("[A-Za-z0-9_-]{1,64}@[A-Za-z0-9_.-]{1,32}")))
                throw new IllegalArgumentException("invalid preflight requirements");
        }
    }

    public record Router(
            boolean enabled, String modelBindingId, double minConfidence, int timeoutSeconds) {
        public Router {
            if (modelBindingId != null) AgentConfiguration.validateId(modelBindingId);
            if (!Double.isFinite(minConfidence)
                    || minConfidence < 0.5
                    || minConfidence > 1
                    || timeoutSeconds < 3
                    || timeoutSeconds > 60)
                throw new IllegalArgumentException("invalid router settings");
        }
    }

    public record Settings(
            long revision,
            RuleRouter.Policy policy,
            Map<String, Requirements> requirements,
            Router router) {
        public Settings(
                long revision, RuleRouter.Policy policy, Map<String, Requirements> requirements) {
            this(revision, policy, requirements, null);
        }

        public Settings {
            if (revision < 0
                    || revision == Long.MAX_VALUE
                    || policy == null
                    || requirements == null
                    || requirements.size() > 64)
                throw new IllegalArgumentException("invalid chat routing settings");
            requirements = Map.copyOf(requirements);
            requirements.keySet().forEach(AgentConfiguration::validateId);
        }
    }

    public record Decision(
            String outcome,
            String source,
            String agentId,
            long agentRevision,
            long policyRevision,
            List<String> ruleIds,
            List<String> reasons) {
        public boolean allowed() {
            return outcome.equals("SELECTED");
        }

        public String message() {
            return switch (outcome) {
                case "AMBIGUOUS" -> "多个 Agent 同时匹配，请明确选择 Agent 后新建对话。";
                case "NO_MATCH" -> "没有匹配且已授权的 Agent，请选择其他 Agent 或联系管理员配置能力。";
                case "NEEDS_INPUT" -> "输入不符合该 Agent 声明的要求，请补充或调整输入。";
                case "NEEDS_NEW_CONVERSATION" -> "该请求匹配其他 Agent，请新建对话选择对应 Agent；当前历史不会自动转交。";
                default -> "执行前检查未通过：" + String.join("；", reasons) + "。请调整配置或授权后再试。";
            };
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionCatalog routerModels;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final AgentConfiguration agents;
    private final SessionSecurity security;
    private final AgentAcl acl;
    private final ObjectProvider<AgentToolManagement> toolManagement;
    private final AdminAudit audit;

    public ConversationPreflight(
            JdbcTemplate db,
            TransactionTemplate tx,
            ObjectMapper json,
            AgentConfiguration agents,
            SessionSecurity security,
            AgentAcl acl,
            ObjectProvider<AgentToolManagement> toolManagement,
            AdminAudit audit) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.agents = agents;
        this.security = security;
        this.acl = acl;
        this.toolManagement = toolManagement;
        this.audit = audit;
    }

    public Settings settings() {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_chat_routing_policy WHERE policy_key=1",
                        String.class);
        return rows.isEmpty()
                ? new Settings(
                        0,
                        new RuleRouter.Policy(
                                "native-chat",
                                "1",
                                List.of(),
                                new RuleRouter.Target("default", "current")),
                        Map.of())
                : decode(rows.getFirst());
    }

    private Settings decode(String raw) {
        try {
            return json.copy()
                    .enable(
                            DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(raw, Settings.class);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid chat routing policy", invalid);
        }
    }

    public Settings request(String raw) {
        if (raw == null || raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65535)
            throw new IllegalArgumentException("chat routing policy too large");
        return decode(raw);
    }

    public Settings save(Settings requested, String actor) {
        return tx.execute(
                status -> {
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_chat_routing_policy WHERE"
                                            + " policy_key=1 FOR UPDATE",
                                    Long.class);
                    long revision = rows.isEmpty() ? 0 : rows.getFirst();
                    if (revision != requested.revision()) throw new AgentConfiguration.Conflict();
                    for (var target : requested.policy().targets()) {
                        AgentConfiguration.validateId(target.id());
                        var agent = agents.get(target.id());
                        if (!target.version().equals("current")
                                && !target.version().equals(Long.toString(agent.revision())))
                            throw new IllegalArgumentException("agent revision mismatch");
                    }
                    requested.requirements().keySet().forEach(agents::get);
                    if (requested.router() != null
                            && requested.router().enabled()
                            && requested.router().modelBindingId() != null) {
                        if (routerModels == null)
                            throw new IllegalArgumentException("router model catalog unavailable");
                        var binding = routerModels.model(requested.router().modelBindingId());
                        routerModels.requireEnabled(binding, null);
                    }
                    var next =
                            new Settings(
                                    revision + 1,
                                    requested.policy(),
                                    requested.requirements(),
                                    requested.router());
                    String body;
                    try {
                        body = json.writeValueAsString(next);
                    } catch (Exception invalid) {
                        throw new IllegalArgumentException("invalid policy");
                    }
                    if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65535)
                        throw new IllegalArgumentException("chat routing policy too large");
                    try {
                        if (rows.isEmpty())
                            db.update(
                                    "INSERT INTO"
                                        + " agent_chat_routing_policy(policy_key,revision,definition_json)"
                                        + " VALUES(1,?,?)",
                                    next.revision(),
                                    body);
                        else
                            db.update(
                                    "UPDATE agent_chat_routing_policy SET"
                                            + " revision=?,definition_json=? WHERE policy_key=1",
                                    next.revision(),
                                    body);
                    } catch (org.springframework.dao.DuplicateKeyException conflict) {
                        throw new AgentConfiguration.Conflict();
                    }
                    audit.record(
                            actor,
                            "",
                            "",
                            "chat_routing_updated",
                            Map.of(
                                    "revision",
                                    next.revision(),
                                    "rule_count",
                                    next.policy().rules().size()));
                    return next;
                });
    }

    public void automatic(String session) {
        db.update(
                "UPDATE agent_chat_routing_session SET automatic=TRUE,resolved=TRUE WHERE"
                        + " session_id=?",
                session);
    }

    public void register(String session, boolean automatic) {
        db.update(
                "INSERT INTO agent_chat_routing_session(session_id,automatic,resolved)"
                        + " VALUES(?,?,?)",
                session,
                automatic,
                !automatic);
    }

    public Decision evaluate(String session, String text, boolean audio) {
        var owner =
                db.queryForMap(
                        "SELECT agent_id,execution_kind,tenant_id FROM agent_session WHERE"
                                + " session_id=?",
                        session);
        String current = (String) owner.get("agent_id");
        if (!"CHAT".equals(owner.get("execution_kind")))
            return new Decision("SELECTED", "EXPLICIT", current, 0, 0, List.of(), List.of());
        var settings = settings();
        var marker =
                db.queryForList(
                        "SELECT automatic,resolved FROM agent_chat_routing_session WHERE"
                                + " session_id=?",
                        session);
        boolean automatic = !marker.isEmpty() && yes(marker.getFirst().get("automatic"));
        boolean first = automatic && !yes(marker.getFirst().get("resolved"));
        // Paused bound Agents reject new commands without consuming their retry identity.
        if (!first || audio) agents.requireEnabled(current);
        // Audio is checked against the bound Agent; task intent is not guessed from untranscribed
        // PCM.
        var envelope =
                json.createObjectNode()
                        .put("text", text == null ? "" : text)
                        .put("channel", audio ? "audio" : "text");
        var identity = security.identity(session);
        var permitted = new HashSet<RuleRouter.Target>();
        for (var target :
                automatic && !audio
                        ? RuleRouter.candidateTargets(settings.policy(), envelope)
                        : Set.<RuleRouter.Target>of())
            try {
                var agent = agents.get(target.id());
                if (agent.enabled()
                        && security.allowsAgent(identity, target.id())
                        && (target.version().equals("current")
                                || target.version().equals(Long.toString(agent.revision()))))
                    permitted.add(target);
            } catch (AgentConfiguration.Missing ignored) {
            }
        var routed = RuleRouter.decide(settings.policy(), envelope, null, permitted);
        String selected = current, source = "EXPLICIT";
        if (first && !audio) {
            if (routed.outcome() != RuleRouter.Outcome.SELECTED)
                return new Decision(
                        routed.outcome().name(),
                        routed.source().name(),
                        "",
                        0,
                        settings.revision(),
                        routed.ruleIds(),
                        List.of("目标不可用或需要明确选择"));
            selected = routed.target().id();
            source = routed.source().name();
        } else if (automatic
                && !audio
                && routed.source() == RuleRouter.Source.RULE
                && (routed.outcome() != RuleRouter.Outcome.SELECTED
                        || !routed.target().id().equals(current)))
            return new Decision(
                    routed.outcome() == RuleRouter.Outcome.SELECTED
                            ? "NEEDS_NEW_CONVERSATION"
                            : routed.outcome().name(),
                    "RULE",
                    current,
                    0,
                    settings.revision(),
                    routed.ruleIds(),
                    List.of("当前会话绑定其他 Agent"));
        var reasons = new ArrayList<String>();
        AgentConfiguration.Configuration agent;
        try {
            agent = agents.get(selected);
            if (!agent.enabled() || !security.allowsAgent(identity, selected))
                throw new IllegalArgumentException();
            agents.preflight(agent);
        } catch (RuntimeException unavailable) {
            return new Decision(
                    "UNAVAILABLE",
                    source,
                    selected,
                    0,
                    settings.revision(),
                    routed.ruleIds(),
                    List.of("Agent 或模型配置不可用"));
        }
        var required = settings.requirements().getOrDefault(selected, new Requirements(null, null));
        if (required.inputSchema() != null)
            try {
                new org.streamagent.infrastructure.validation.BoundedJsonSchema(
                                required.inputSchema())
                        .parse(envelope.toString(), 16000);
            } catch (IllegalArgumentException invalid) {
                return new Decision(
                        "NEEDS_INPUT",
                        source,
                        selected,
                        agent.revision(),
                        settings.revision(),
                        routed.ruleIds(),
                        List.of("输入不符合已声明的 Schema"));
            }
        var manager = required.tools().isEmpty() ? null : toolManagement.getIfAvailable();
        if (!required.tools().isEmpty() && manager == null)
            return new Decision(
                    "UNAVAILABLE",
                    source,
                    selected,
                    agent.revision(),
                    settings.revision(),
                    routed.ruleIds(),
                    List.of("工具目录不可用"));
        var catalog = manager == null ? List.<Map<String, Object>>of() : manager.catalog();
        var toolIdentity =
                required.tools().isEmpty()
                        ? identity
                        : security.preflightIdentity(session, selected);
        var bound =
                agent.tools() == null
                        ? agent.allowedTools().stream()
                                .map(t -> t + "@1")
                                .collect(java.util.stream.Collectors.toSet())
                        : agent.tools().stream()
                                .filter(t -> t.enabled())
                                .map(t -> t.name() + "@" + t.version())
                                .collect(java.util.stream.Collectors.toSet());
        for (var ref : required.tools()) {
            int at = ref.lastIndexOf('@');
            String name = ref.substring(0, at), version = ref.substring(at + 1);
            var tool =
                    catalog.stream()
                            .filter(
                                    t ->
                                            name.equals(t.get("name"))
                                                    && version.equals(t.get("version")))
                            .findFirst();
            if (!bound.contains(ref)
                    || tool.isEmpty()
                    || !Boolean.TRUE.equals(tool.get().get("available")))
                reasons.add("缺少已配置且可用的工具 " + ref);
            else if ("MODEL".equals(tool.get().get("executor"))
                    && !security.allowsTool(
                            toolIdentity, name, "WRITE".equals(tool.get().get("effect"))))
                reasons.add("缺少工具调用权限 " + name);
        }
        var grants =
                required.permissions().isEmpty()
                        ? List.<AgentAcl.Permission>of()
                        : acl.get(selected, "", Objects.toString(owner.get("tenant_id"), ""))
                                .permissions();
        for (var permission : required.permissions())
            for (var action : permission.actions())
                if (!AgentAcl.allows(grants, permission.resource(), action))
                    reasons.add("缺少已声明的资源操作权限");
        return new Decision(
                reasons.isEmpty() ? "SELECTED" : "UNAVAILABLE",
                source,
                selected,
                agent.revision(),
                settings.revision(),
                routed.ruleIds(),
                List.copyOf(reasons));
    }

    private static boolean yes(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number n && n.intValue() != 0;
    }

    public void accepted(String session, String run, Decision decision) {
        if (decision.allowed())
            db.update(
                    "UPDATE agent_chat_routing_session SET resolved=TRUE WHERE session_id=?",
                    session);
        try {
            db.update(
                    "INSERT INTO agent_chat_preflight(run_id,session_id,decision_json)"
                            + " VALUES(?,?,?)",
                    run,
                    session,
                    json.writeValueAsString(decision));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    public Map<String, Object> read(String session, String run) {
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run WHERE session_id=? AND run_id=?",
                        Integer.class,
                        session,
                        run)
                != 1)
            throw new org.streamagent.infrastructure.persistence.DurableStore.ProtocolException(
                    "run_not_found", 0);
        var rows =
                db.queryForList(
                        "SELECT decision_json FROM agent_chat_preflight WHERE session_id=? AND"
                                + " run_id=?",
                        String.class,
                        session,
                        run);
        if (rows.isEmpty()) return Map.of("recorded", false);
        try {
            return Map.of("recorded", true, "decision", json.readTree(rows.getFirst()));
        } catch (Exception invalid) {
            throw new IllegalStateException(invalid);
        }
    }
}
