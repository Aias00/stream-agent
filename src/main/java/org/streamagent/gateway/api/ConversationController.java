package org.streamagent.gateway.api;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.conversation.Conversations;
import org.streamagent.gateway.http.DatabaseTasks;
import reactor.core.publisher.*;
import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name={"agent.api.enabled","agent.api.conversations-enabled"},havingValue="true")
@RequestMapping("/api/v1/conversations")
public class ConversationController {
    private final Conversations conversations;private final ApiAccess access;private final ApiTransport transport;private final DatabaseTasks db;
    private final ConversationEvents events;private final ApiEventStreams streams;
    public ConversationController(Conversations conversations,ApiAccess access,ApiTransport transport,DatabaseTasks db,ConversationEvents events,ApiEventStreams streams){this.conversations=conversations;this.access=access;this.transport=transport;this.db=db;this.events=events;this.streams=streams;}
    @ModelAttribute void headers(ServerHttpResponse response){response.getHeaders().setCacheControl("no-store");response.getHeaders().set("X-Content-Type-Options","nosniff");}
    public record Create(String capability_id,String capability_version){
        public Create{Conversations.identifier(capability_id,100);Conversations.identifier(capability_version,32);}
        @com.fasterxml.jackson.annotation.JsonAnySetter public void unknown(String key,Object value){throw new IllegalArgumentException("unknown conversation field");}
    }
    public record Input(String text){
        public Input{if(text==null || text.isBlank() || text.length()>4000)throw new IllegalArgumentException("invalid turn input");}
        @com.fasterxml.jackson.annotation.JsonAnySetter public void unknown(String key,Object value){throw new IllegalArgumentException("unknown turn field");}
    }
    @PostMapping public Mono<ResponseEntity<Map<String,Object>>> create(ServerHttpRequest request,@RequestHeader("Idempotency-Key")String key,@RequestBody Create body){return db.call(()->ResponseEntity.status(201).body(conversations.create(transport.authenticate(request,access,"conversations:create"),key,body.capability_id(),body.capability_version())));}
    @GetMapping("/{id}") public Mono<Map<String,Object>> view(ServerHttpRequest request,@PathVariable String id){return db.call(()->conversations.view(transport.authenticate(request,access,"conversations:read"),id));}
    @PostMapping("/{id}/turns") public Mono<Conversations.Turn> turn(ServerHttpRequest request,@PathVariable String id,@RequestHeader("Idempotency-Key")String key,@RequestBody Input body){return db.call(()->conversations.turn(transport.authenticate(request,access,"conversations:write"),id,key,body.text(),null,"",null));}
    @GetMapping("/{id}/turns/{turn}") public Mono<Map<String,Object>> getTurn(ServerHttpRequest request,@PathVariable String id,@PathVariable String turn){return db.call(()->conversations.getTurn(transport.authenticate(request,access,"conversations:read"),id,turn));}
    @PostMapping("/{id}/turns/{turn}/cancel") public Mono<Map<String,Object>> cancel(ServerHttpRequest request,@PathVariable String id,@PathVariable String turn){return db.call(()->conversations.cancel(transport.authenticate(request,access,"conversations:write"),id,turn));}
    @PostMapping("/{id}/close") public Mono<Map<String,Object>> close(ServerHttpRequest request,@PathVariable String id){return db.call(()->conversations.close(transport.authenticate(request,access,"conversations:write"),id));}
    public record MemoryInput(String text,Long ttl_seconds){}
    @GetMapping("/{id}/memory") public Mono<Map<String,Object>> memory(ServerHttpRequest request,@PathVariable String id){return db.call(()->Map.of("items",conversations.memories(transport.authenticate(request,access,"conversations:read"),id)));}
    @PutMapping("/{id}/memory/{key}") public Mono<org.streamagent.domain.context.MemoryService.Memory> putMemory(ServerHttpRequest request,@PathVariable String id,@PathVariable String key,@RequestBody MemoryInput body){return db.call(()->conversations.putMemory(transport.authenticate(request,access,"conversations:write"),id,key,body.text(),body.ttl_seconds()));}
    @DeleteMapping("/{id}/memory/{key}") public Mono<Map<String,Object>> deleteMemory(ServerHttpRequest request,@PathVariable String id,@PathVariable String key){return db.call(()->Map.of("deleted",conversations.deleteMemory(transport.authenticate(request,access,"conversations:write"),id,key)));}
    @GetMapping(value="/{id}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<org.springframework.http.codec.ServerSentEvent<Map<String,Object>>>>> events(ServerHttpRequest request,@PathVariable String id){return streams.response(events,()->{
        var cursors=request.getHeaders().get("Last-Event-ID");if(cursors!=null && cursors.size()!=1)throw new ApiProblem(400,"INVALID_EVENT_CURSOR");
        return events.open(transport.authenticate(request,access,"conversations:read"),id,cursors==null?null:cursors.getFirst(),true,1,null);
    });}
}
