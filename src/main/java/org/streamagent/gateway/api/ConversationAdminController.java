package org.streamagent.gateway.api;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.server.reactive.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.conversation.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;
import reactor.core.publisher.Mono;
import java.util.*;
import java.util.function.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name={"agent.api.enabled","agent.api.conversations-enabled"},havingValue="true")
@RequestMapping("/api/admin/console/integrations")
public class ConversationAdminController {
    private final Conversations conversations;private final AdminSecurity admin;private final DatabaseTasks db;private final ApiTransport transport;
    public ConversationAdminController(Conversations conversations,AdminSecurity admin,DatabaseTasks db,ApiTransport transport){this.conversations=conversations;this.admin=admin;this.db=db;this.transport=transport;}
    private <T>Mono<T> write(ServerHttpRequest request,Function<String,T> work){return db.call(()->{transport.require(request);return work.apply(admin.authenticate(request,true).actor());});}
    @PostMapping("/conversation-capabilities") public Mono<Conversations.Definition> publish(ServerHttpRequest request,@RequestBody Conversations.Publication body,@RequestParam Long expectedAgentRevision){return write(request,actor->conversations.publish(body,expectedAgentRevision,actor));}
    @GetMapping("/conversation-capabilities") public Mono<Map<String,Object>> list(ServerHttpRequest request){return db.call(()->{transport.require(request);admin.authenticate(request,false);return Map.of("items",conversations.publications());});}
    @PostMapping("/speech-policies") public Mono<SpeechPolicy> speech(ServerHttpRequest request,@RequestBody SpeechPolicy body){return write(request,actor->conversations.publishSpeech(body,actor));}
    @GetMapping("/speech-policies") public Mono<Map<String,Object>> speechPolicies(ServerHttpRequest request){return db.call(()->{transport.require(request);admin.authenticate(request,false);return Map.of("items",conversations.speechPolicies());});}
    @PutMapping("/speech-policies/{id}/versions/{version}") public Mono<Map<String,Object>> speechState(ServerHttpRequest request,@PathVariable String id,@PathVariable String version,@RequestBody State body){return write(request,actor->{conversations.enableSpeech(id,version,body.enabled(),actor);return Map.of("enabled",body.enabled());});}
    public record State(Boolean enabled){public State{if(enabled==null)throw new IllegalArgumentException("enabled required");}}
    @PutMapping("/conversation-capabilities/{id}/versions/{version}") public Mono<Map<String,Object>> enable(ServerHttpRequest request,@PathVariable String id,@PathVariable String version,@RequestBody State body){return write(request,actor->{conversations.enable(id,version,body.enabled(),actor);return Map.of("enabled",body.enabled());});}
    @PutMapping("/conversation-capabilities/{id}/versions/{version}/clients/{client}") public Mono<Map<String,Object>> grant(ServerHttpRequest request,@PathVariable String id,@PathVariable String version,@PathVariable String client,@RequestBody State body){return write(request,actor->{conversations.grant(client,id,version,body.enabled(),actor);return Map.of("enabled",body.enabled());});}
}
