package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SharedKnowledge;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.Function;

/**
 * Global console authority is explicit; ordinary knowledge:write never grants shared resource
 * administration.
 */
@RestController
@EnabledRole("gateway")
@RequestMapping("/api/admin/console/tenants/{tenant}/knowledge")
public class SharedKnowledgeController {
    private final DatabaseTasks tasks;
    private final AdminSecurity admin;
    private final SharedKnowledge knowledge;
    private final AgentConfiguration agents;

    public SharedKnowledgeController(
            DatabaseTasks tasks,
            AdminSecurity admin,
            SharedKnowledge knowledge,
            AgentConfiguration agents) {
        this.tasks = tasks;
        this.admin = admin;
        this.knowledge = knowledge;
        this.agents = agents;
    }

    @ModelAttribute
    void headers(org.springframework.http.server.reactive.ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private <T> Mono<T> call(ServerHttpRequest request, boolean write, Function<String, T> action) {
        return tasks.call(
                () -> {
                    try {
                        var session = admin.authenticate(request, write);
                        return action.apply(session.actor());
                    } catch (AdminSecurity.Rejected ex) {
                        throw new ResponseStatusException(ex.status, ex.code);
                    } catch (SharedKnowledge.Conflict ex) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "knowledge_changed");
                    } catch (SharedKnowledge.Missing
                            | OrganizationAccess.Missing
                            | AgentConfiguration.Missing ex) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                    } catch (IllegalArgumentException ex) {
                        throw new ResponseStatusException(
                                HttpStatus.BAD_REQUEST, "invalid knowledge request");
                    }
                });
    }

    public record Document(long revision, String title, String source, String content) {}

    @GetMapping
    public Mono<Map<String, Object>> libraries(
            ServerHttpRequest request, @PathVariable String tenant) {
        return call(request, false, actor -> Map.of("items", knowledge.libraries(tenant)));
    }

    @PutMapping("/{library}")
    public Mono<SharedKnowledge.Library> update(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String library,
            @RequestBody SharedKnowledge.Library body) {
        return call(
                request,
                true,
                actor -> {
                    if (!library.equals(body.id()))
                        throw new IllegalArgumentException("library id mismatch");
                    body.allowedAgents().forEach(agents::get);
                    return knowledge.update(tenant, body, actor);
                });
    }

    @GetMapping("/{library}/documents")
    public Mono<Map<String, Object>> documents(
            ServerHttpRequest request, @PathVariable String tenant, @PathVariable String library) {
        return call(request, false, actor -> Map.of("items", knowledge.documents(tenant, library)));
    }

    @PostMapping("/{library}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<Map<String, Object>> ingest(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String library,
            @RequestBody Document body) {
        return call(
                request,
                true,
                actor ->
                        knowledge.ingest(
                                tenant,
                                library,
                                body.revision(),
                                body.title(),
                                body.source() == null ? "" : body.source(),
                                body.content(),
                                actor));
    }

    @DeleteMapping("/{library}/documents/{document}")
    public Mono<Map<String, Boolean>> delete(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String library,
            @PathVariable String document,
            @RequestParam long revision) {
        return call(
                request,
                true,
                actor ->
                        Map.of(
                                "deleted",
                                knowledge.deleteDocument(
                                        tenant, library, document, revision, actor)));
    }
}
