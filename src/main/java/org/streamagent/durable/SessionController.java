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
    private final DurableStore store;
    private final DatabaseTasks tasks;
    public SessionController(DurableStore store,DatabaseTasks tasks){this.store=store;this.tasks=tasks;}
    @PostMapping public Mono<DurableStore.Credentials> create(@RequestBody Map<String,String> body) {
        return tasks.call(()->store.create(body.get("client_stream_id")));
    }
    @GetMapping("/{id}") public Mono<Map<String,Object>> snapshot(@PathVariable String id,@RequestHeader("Authorization") String bearer,@RequestHeader("X-Client-Stream")String stream) {
        return tasks.call(()->{try{store.authenticate(id,bearer.replaceFirst("^Bearer ",""),stream);return store.snapshot(id);}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}});
    }
}
