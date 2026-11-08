package org.streamagent.gateway.security;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import reactor.core.publisher.Mono;
import org.streamagent.domain.security.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.ContextService;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.*;
import org.streamagent.infrastructure.observability.TaskMetrics;
import java.util.*;

/** Account read projections reuse the existing audits/metrics, without requiring a writer capability. */
@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/account/conversations/{id}")
public final class AccountConversationReads {
    private final AccountConversations accounts;private final DatabaseTasks database;private final SessionSecurity security;private final AgentConfiguration agents;private final DurableStore store;private final TaskMetrics metrics;private final ContextService context;private final ToolLedger tools;
    public AccountConversationReads(AccountConversations accounts,DatabaseTasks database,SessionSecurity security,AgentConfiguration agents,DurableStore store,TaskMetrics metrics,ContextService context,ToolLedger tools){this.accounts=accounts;this.database=database;this.security=security;this.agents=agents;this.store=store;this.metrics=metrics;this.context=context;this.tools=tools;}
    @GetMapping("/agents") public Mono<Map<String,Object>> agents(@RequestHeader("Authorization")String bearer,@PathVariable String id){return database.call(()->accounts.read(bearer,id,()->{var caller=security.identity(id);return Map.of("items",agents.list().stream().filter(agent->agent.enabled() && security.allowsAgent(caller,agent.id())).map(agent->Map.of("id",agent.id(),"name",agent.name())).toList());}));}
    @GetMapping("/metrics") public Mono<Map<String,Object>> metrics(@RequestHeader("Authorization")String bearer,@PathVariable String id){return database.call(()->accounts.read(bearer,id,()->Map.of("summary",metrics.summary(id,0,Long.MAX_VALUE),"runs",metrics.runs(id))));}
    @GetMapping("/runs/{run}/{section}") public Mono<Object> run(@RequestHeader("Authorization")String bearer,@PathVariable String id,@PathVariable String run,@PathVariable String section,@RequestParam(defaultValue="0")long after,@RequestParam(defaultValue="100")int limit){return database.call(()->accounts.read(bearer,id,()->{
        var owned=store.run(run);if(owned==null || !owned.sessionId().equals(id))throw SessionSecurity.denied();
        return switch(section){case "recovery"->store.recoveryAssessment(id,run);case "history"->store.executionHistory(id,run,after,limit);case "context"->context.audit(id,run);case "tools"->tools.calls(id,run);case "steps"->metrics.steps(id,run);default->throw new IllegalArgumentException("unknown run detail section");};
    }));}
    @ExceptionHandler(DurableStore.ProtocolException.class) public ResponseEntity<Map<String,String>> denied(){return ResponseEntity.status(404).body(Map.of("error","conversation_not_found"));}
}
