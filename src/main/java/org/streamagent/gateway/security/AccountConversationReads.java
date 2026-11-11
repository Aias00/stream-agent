package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.observability.TaskMetrics;
import org.streamagent.infrastructure.persistence.*;

import reactor.core.publisher.Mono;

import java.util.*;

/**
 * Account read projections reuse the existing audits/metrics, without requiring a writer
 * capability.
 */
@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/account/conversations/{id}")
public final class AccountConversationReads {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.infrastructure.persistence.ModelRouteJournal routes;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.routing.ConversationPreflight preflight;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.AccountWorkItems accountWork;

    private final AccountConversations accounts;
    private final DatabaseTasks database;
    private final SessionSecurity security;
    private final AgentConfiguration agents;
    private final DurableStore store;
    private final TaskMetrics metrics;
    private final ContextService context;
    private final ToolLedger tools;

    public AccountConversationReads(
            AccountConversations accounts,
            DatabaseTasks database,
            SessionSecurity security,
            AgentConfiguration agents,
            DurableStore store,
            TaskMetrics metrics,
            ContextService context,
            ToolLedger tools) {
        this.accounts = accounts;
        this.database = database;
        this.security = security;
        this.agents = agents;
        this.store = store;
        this.metrics = metrics;
        this.context = context;
        this.tools = tools;
    }

    @GetMapping("/agents")
    public Mono<Map<String, Object>> agents(
            @RequestHeader("Authorization") String bearer, @PathVariable String id) {
        return database.call(
                () ->
                        accounts.read(
                                bearer,
                                id,
                                () -> {
                                    var caller = security.identity(id);
                                    return Map.of(
                                            "items",
                                            agents.list().stream()
                                                    .filter(
                                                            agent ->
                                                                    agent.enabled()
                                                                            && security.allowsAgent(
                                                                                    caller,
                                                                                    agent.id()))
                                                    .map(
                                                            agent ->
                                                                    Map.of(
                                                                            "id",
                                                                            agent.id(),
                                                                            "name",
                                                                            agent.name()))
                                                    .toList());
                                }));
    }

    @GetMapping("/metrics")
    public Mono<Map<String, Object>> metrics(
            @RequestHeader("Authorization") String bearer, @PathVariable String id) {
        return database.call(
                () ->
                        accounts.read(
                                bearer,
                                id,
                                () ->
                                        Map.of(
                                                "summary",
                                                metrics.summary(id, 0, Long.MAX_VALUE),
                                                "runs",
                                                metrics.runs(id))));
    }

    @GetMapping("/runs/{run}/{section}")
    public Mono<Object> run(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @PathVariable String run,
            @PathVariable String section,
            @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "100") int limit) {
        return database.call(
                () ->
                        accounts.read(
                                bearer,
                                id,
                                () -> {
                                    var owned = store.run(run);
                                    if (owned == null || !owned.sessionId().equals(id))
                                        throw SessionSecurity.denied();
                                    return switch (section) {
                                        case "routing" -> routes.read(id, run);
                                        case "preflight" -> preflight.read(id, run);
                                        case "task" -> task(id, run);
                                        case "recovery" -> store.recoveryAssessment(id, run);
                                        case "history" ->
                                                store.executionHistory(id, run, after, limit);
                                        case "context" -> context.audit(id, run);
                                        case "tools" -> tools.calls(id, run);
                                        case "steps" -> metrics.steps(id, run);
                                        default ->
                                                throw new IllegalArgumentException(
                                                        "unknown run detail section");
                                    };
                                }));
    }

    private Map<String, Object> task(String session, String id) {
        var run = store.run(id);
        if (run == null || !run.sessionId().equals(session)) throw SessionSecurity.denied();
        var result = new LinkedHashMap<String, Object>();
        result.put("id", id);
        result.put("session_id", session);
        result.put("status", run.status());
        result.put("input", run.text() == null ? "" : run.text());
        String output = run.output() == null ? "" : run.output();
        int end = Math.min(output.length(), 65536);
        if (end > 0 && end < output.length() && Character.isHighSurrogate(output.charAt(end - 1)))
            end--;
        result.put("output", output.substring(0, end));
        result.put("output_truncated", end < output.length());
        result.put("created_at", run.createdAt());
        result.put("started_at", run.startedAt());
        var actions = new ArrayList<String>();
        var caller = security.identity(session);
        if (caller.permissions().contains("runs:cancel")
                && Set.of("CREATED", "RUNNING").contains(run.status())) actions.add("stop");
        if (caller.permissions().contains("runs:execute")
                && (accountWork == null || accountWork.acceptsInput(session))) {
            actions.add("supplement");
            if (Set.of("FAILED", "CANCELLED", "RECOVERY_REQUIRED").contains(run.status()))
                actions.add("retry");
        }
        result.put("actions", actions);
        return result;
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, String>> denied() {
        return ResponseEntity.status(404).body(Map.of("error", "conversation_not_found"));
    }
}
