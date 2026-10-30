package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.gateway.http.DatabaseTasks;
import reactor.core.publisher.Mono;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

/** Authenticated administrator trials using an existing application's current credential policy. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name={"agent.api.enabled","agent.api.executions-enabled"},havingValue="true")
@RequestMapping("/api/admin/console/integrations/clients/{client}/execution-trials")
public class AdminExecutionTrialsController {
    private final AdminExecutionTrials trials;private final ExecutionTasks tasks;private final AdminSecurity admin;
    private final DatabaseTasks database;private final ApiTransport transport;
    public AdminExecutionTrialsController(AdminExecutionTrials trials,ExecutionTasks tasks,AdminSecurity admin,DatabaseTasks database,ApiTransport transport) {
        this.trials=trials;this.tasks=tasks;this.admin=admin;this.database=database;this.transport=transport;
    }
    @ModelAttribute void headers(ServerHttpResponse response){response.getHeaders().setCacheControl("no-store");response.getHeaders().set("X-Content-Type-Options","nosniff");}
    private String administrator(ServerHttpRequest request,boolean mutation) {
        transport.require(request);
        // A selected key ID is configuration for a privileged trial, not another HTTP credential.
        // Only the management Cookie authenticates this endpoint.
        if(request.getHeaders().containsKey("X-API-Key") || request.getHeaders().containsKey("Authorization"))throw new ApiProblem(400,"AMBIGUOUS_AUTHENTICATION");
        return admin.authenticate(request,mutation).actor();
    }
    private String keyId(ServerHttpRequest request) {
        var values=request.getQueryParams().get("key_id");
        if(values==null || values.size()!=1 || !values.getFirst().matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))throw new ApiProblem(400,"INVALID_TRIAL_KEY");
        return values.getFirst();
    }
    private String commandKey(ServerHttpRequest request) {
        var values=request.getHeaders().get("Idempotency-Key");
        if(values==null || values.size()!=1 || !values.getFirst().matches("[a-zA-Z0-9_.:-]{1,128}"))throw new ApiProblem(400,"INVALID_IDEMPOTENCY_KEY");return values.getFirst();
    }
    private <T>Mono<T> read(ServerHttpRequest request,Supplier<T> work){return database.call(()->{administrator(request,false);return work.get();});}
    @GetMapping("/capabilities")
    public Mono<CatalogPage<Map<String,Object>>> capabilities(ServerHttpRequest request,@PathVariable String client,@RequestParam(defaultValue="100")int limit,@RequestParam(required=false)String cursor) {
        return read(request,()->trials.capabilities(client,keyId(request),limit,cursor));
    }
    @GetMapping
    public Mono<CatalogPage<Map<String,Object>>> recent(ServerHttpRequest request,@PathVariable String client,@RequestParam(defaultValue="20")int limit,@RequestParam(required=false)String cursor) {
        return read(request,()->trials.recent(client,keyId(request),limit,cursor));
    }
    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String,Object>>> submit(ServerHttpRequest request,@PathVariable String client,@RequestBody String body) {
        return Mono.deferContextual(context->{String parent=ApiTaskTracing.parent(request,context);return database.call(()->{
            String actor=administrator(request,true),key=keyId(request),command=commandKey(request);
            var value=trials.submit(client,key,command,tasks.request(ExecutionApiJson.parse(body,65536)),parent,actor);
            String path="/api/admin/console/integrations/clients/"+org.springframework.web.util.UriUtils.encodePathSegment(client,StandardCharsets.UTF_8)+"/execution-trials/"+value.get("id")+"?key_id="+key;
            return ResponseEntity.accepted().location(URI.create(path)).body(value);
        });});
    }
    @GetMapping("/{id}")
    public Mono<Map<String,Object>> view(ServerHttpRequest request,@PathVariable String client,@PathVariable String id){return read(request,()->trials.view(client,keyId(request),id));}
    @GetMapping("/{id}/result")
    public Mono<Map<String,Object>> result(ServerHttpRequest request,@PathVariable String client,@PathVariable String id){return read(request,()->trials.result(client,keyId(request),id));}
    @GetMapping("/{id}/interactions")
    public Mono<Map<String,Object>> interactions(ServerHttpRequest request,@PathVariable String client,@PathVariable String id){return read(request,()->trials.interactions(client,keyId(request),id));}
    @GetMapping("/{id}/interactions/{interaction}")
    public Mono<Map<String,Object>> interaction(ServerHttpRequest request,@PathVariable String client,@PathVariable String id,@PathVariable String interaction){return read(request,()->trials.interaction(client,keyId(request),id,interaction));}
    @PostMapping(value="/{id}/interactions/{interaction}/responses",consumes=MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String,Object>> respond(ServerHttpRequest request,@PathVariable String client,@PathVariable String id,@PathVariable String interaction,@RequestBody String raw) {
        return database.call(()->{
            String actor=administrator(request,true),key=keyId(request),command=commandKey(request);var body=ExecutionApiJson.parse(raw,65536);
            ExecutionApiJson.fields(body,"expected_revision","request_hash","response");
            return trials.respond(client,key,id,interaction,ExecutionApiJson.revision(body,"expected_revision"),ExecutionApiJson.requestHash(body),body.get("response"),command,actor);
        });
    }
    @PostMapping(value="/{id}/cancel",consumes=MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String,Object>> cancel(ServerHttpRequest request,@PathVariable String client,@PathVariable String id,@RequestBody String raw) {
        return database.call(()->{
            String actor=administrator(request,true),key=keyId(request),command=commandKey(request);var body=ExecutionApiJson.parse(raw,65536);
            ExecutionApiJson.fields(body,"expected_revision");
            return trials.cancel(client,key,id,ExecutionApiJson.revision(body,"expected_revision"),command,actor);
        });
    }
}
