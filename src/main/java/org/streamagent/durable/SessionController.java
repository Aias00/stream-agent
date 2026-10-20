package org.streamagent.durable;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import java.util.Map;

@RestController
@RequestMapping("/api/sessions")
public class SessionController {
    private final DurableStore store;
    public SessionController(DurableStore store){this.store=store;}
    @PostMapping public Mono<DurableStore.Credentials> create(@RequestBody Map<String,String> body) {
        return Mono.fromCallable(()->store.create(body.get("client_stream_id"))).subscribeOn(Schedulers.boundedElastic());
    }
    @GetMapping("/{id}") public Mono<Map<String,Object>> snapshot(@PathVariable String id,@RequestHeader("Authorization") String bearer,@RequestHeader("X-Client-Stream")String stream) {
        return Mono.fromCallable(()->{try{store.authenticate(id,bearer.replaceFirst("^Bearer ",""),stream);return store.snapshot(id);}catch(DurableStore.ProtocolException ex){throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);}}).subscribeOn(Schedulers.boundedElastic());
    }
}
