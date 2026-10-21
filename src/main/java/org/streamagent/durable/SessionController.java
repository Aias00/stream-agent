package org.streamagent.durable;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import java.util.Map;

@RestController
@RequestMapping("/api/sessions")
@org.streamagent.deployment.EnabledRole("gateway")
public class SessionController {
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.security.SessionSecurity security;
    private final DurableStore store;
    private final DatabaseTasks tasks;
    public SessionController(DurableStore store,DatabaseTasks tasks){this.store=store;this.tasks=tasks;}
    @PostMapping public Mono<DurableStore.Credentials> create(@RequestBody Map<String,String> body,@RequestHeader(value="Authorization",required=false)String authorization) {
        return tasks.call(()->{try{return store.create(body.get("client_stream_id"),security.verify(authorization));}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}});
    }
    @PostMapping("/{id}/identity") public Mono<Map<String,Boolean>> refresh(@PathVariable String id,@RequestHeader("Authorization")String jwt,@RequestHeader("X-Session-Token")String token,@RequestHeader("X-Client-Stream")String stream) {
        if(!security.enabled())throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return tasks.call(()->{try{store.refreshIdentity(id,token,stream,security.verify(jwt));return Map.of("refreshed",true);}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}});
    }
    @DeleteMapping("/{id}") public Mono<Map<String,Boolean>> revoke(@PathVariable String id,@RequestHeader("Authorization")String bearer,@RequestHeader("X-Client-Stream")String stream) {
        return tasks.call(()->{try{return store.sessionTransaction(id,()->{store.authenticate(id,bearer.replaceFirst("^Bearer ",""),stream);store.revoke(id);return Map.of("revoked",true);});}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}});
    }
    @GetMapping("/{id}") public Mono<Map<String,Object>> snapshot(@PathVariable String id,@RequestHeader("Authorization") String bearer,@RequestHeader("X-Client-Stream")String stream) {
        return tasks.call(()->{try{return store.sessionTransaction(id,()->{store.authenticate(id,bearer.replaceFirst("^Bearer ",""),stream);security.require(id,"runs:read");return store.snapshot(id);});}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}});
    }
}
