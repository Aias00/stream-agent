package org.streamagent.context;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.durable.*;
import org.streamagent.deployment.EnabledRole;
import reactor.core.publisher.Mono;
import java.util.*;
import java.util.function.Supplier;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/sessions/{session}")
public class ContextController {
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.security.SessionSecurity security;
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.security.TenantGovernance governance;
    private final DurableStore store;
    private final DatabaseTasks tasks;
    private final KnowledgeService knowledge;
    private final MemoryService memory;
    private final ContextService context;
    private final org.streamagent.tools.ToolLedger tools;
    private final org.streamagent.observability.TaskMetrics metrics;
    public ContextController(DurableStore store,DatabaseTasks tasks,KnowledgeService knowledge,MemoryService memory,ContextService context,org.streamagent.tools.ToolLedger tools,org.streamagent.observability.TaskMetrics metrics){this.tools=tools;this.metrics=metrics;this.store=store;this.tasks=tasks;this.knowledge=knowledge;this.memory=memory;this.context=context;}
    private <T>Mono<T> authorized(String session,String token,String stream,Supplier<T> work){return tasks.call(()-> {
        try{return governance.session(session,()->store.sessionTransaction(session,()-> {
            store.authenticate(session,token.replaceFirst("^Bearer ",""),stream);
            try{return work.get();}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.FORBIDDEN);}catch(IllegalArgumentException ex){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"invalid context request");}
        }));}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}
    });}
    public record Document(String title,String source,String content){}
    public record Search(String query,Integer top_k){}
    public record Fact(String text,Double importance,Long ttl_seconds){}
    @PostMapping("/knowledge") public Mono<Map<String,Object>> ingest(@PathVariable String session,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream,@RequestBody Document document){return authorized(session,token,stream,()->{security.require(session,"knowledge:write");return knowledge.ingest(session,document.title(),document.source()==null?"":document.source(),document.content());});}
    @GetMapping("/knowledge") public Mono<List<Map<String,Object>>> documents(@PathVariable String session,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"knowledge:read");return knowledge.list(session);});}
    @DeleteMapping("/knowledge/{document}") public Mono<Map<String,Boolean>> deleteDocument(@PathVariable String session,@PathVariable String document,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"knowledge:write");return Map.of("deleted",knowledge.delete(session,document));});}
    @PostMapping("/knowledge/search") public Mono<List<Retriever.Hit>> search(@PathVariable String session,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream,@RequestBody Search search){return authorized(session,token,stream,()->{security.require(session,"knowledge:read");return knowledge.retrieve(session,search.query(),search.top_k()==null?4:search.top_k(),4000);});}
    @PutMapping("/memory/{key}") public Mono<MemoryService.Memory> putMemory(@PathVariable String session,@PathVariable String key,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream,@RequestBody Fact fact){return authorized(session,token,stream,()->{security.require(session,"memory:write");return memory.put(session,key,fact.text(),fact.importance(),fact.ttl_seconds());});}
    @GetMapping("/memory") public Mono<List<MemoryService.Memory>> memories(@PathVariable String session,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"memory:read");return memory.list(session);});}
    @DeleteMapping("/memory/{key}") public Mono<Map<String,Boolean>> forget(@PathVariable String session,@PathVariable String key,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"memory:write");return Map.of("deleted",memory.delete(session,key));});}
    @GetMapping("/runs/{run}/context") public Mono<Map<String,Object>> audit(@PathVariable String session,@PathVariable String run,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"runs:read");return context.audit(session,run);});}
    @GetMapping("/runs/{run}/tools") public Mono<List<Map<String,Object>>> toolCalls(@PathVariable String session,@PathVariable String run,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"runs:read");return tools.calls(session,run);});}
    @GetMapping("/runs/{run}/steps") public Mono<List<Map<String,Object>>> steps(@PathVariable String session,@PathVariable String run,@RequestHeader("Authorization")String token,@RequestHeader("X-Client-Stream")String stream){return authorized(session,token,stream,()->{security.require(session,"runs:read");return metrics.steps(session,run);});}

}
