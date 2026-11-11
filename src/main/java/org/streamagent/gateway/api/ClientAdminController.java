package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.model.ExecutionSelection.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/admin/console/integrations")
public class ClientAdminController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.admin.ExecutionCatalog catalog;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.tools.SandboxPolicyCatalog sandboxPolicies;

    private final ApiTasks tasks;
    private final ApiAccess access;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public ClientAdminController(
            ApiAccess access,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport,
            ApiTasks tasks) {
        this.tasks = tasks;
        this.access = access;
        this.admin = admin;
        this.database = database;
        this.transport = transport;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private AgentToolConfigurationService agentTools;

    @GetMapping("/agents/{agent}/tools")
    public Mono<AgentToolConfigurationService.Configuration> agentTools(
            ServerHttpRequest request, @PathVariable String agent) {
        return read(request, () -> agentTools.get(agent));
    }

    @PutMapping("/agents/{agent}/tools")
    public Mono<AgentToolConfigurationService.Configuration> agentTools(
            ServerHttpRequest request,
            @PathVariable String agent,
            @RequestBody AgentToolConfigurationService.Configuration body) {
        return write(request, actor -> agentTools.save(agent, body, actor));
    }

    @org.springframework.beans.factory.annotation.Autowired private TaskDeliveryTools deliveryTools;

    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryToolCatalog deliveryCatalog;

    @GetMapping("/delivery-tool-catalog")
    public Mono<Map<String, Object>> deliveryToolCatalog(ServerHttpRequest request) {
        return read(request, () -> Map.of("items", deliveryCatalog.list()));
    }

    @GetMapping("/agents/{agent}/delivery-tools")
    public Mono<TaskDeliveryTools.Policy> deliveryTools(
            ServerHttpRequest request, @PathVariable String agent) {
        return read(request, () -> deliveryTools.policy(agent));
    }

    @PutMapping("/agents/{agent}/delivery-tools")
    public Mono<TaskDeliveryTools.Policy> deliveryTools(
            ServerHttpRequest request,
            @PathVariable String agent,
            @RequestBody TaskDeliveryTools.Policy body) {
        return write(request, actor -> deliveryTools.save(agent, body, actor));
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private <T> Mono<T> read(ServerHttpRequest request, Supplier<T> work) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return work.get();
                });
    }

    private <T> Mono<T> write(ServerHttpRequest request, Function<String, T> work) {
        return database.call(
                () -> {
                    transport.require(request);
                    return work.apply(admin.authenticate(request, true).actor());
                });
    }

    @GetMapping("/clients")
    public Mono<CatalogPage<ApiAccess.Client>> clients(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> access.clients(limit, cursor));
    }

    @GetMapping("/model-routes")
    public Mono<Map<String, Object>> routes(ServerHttpRequest request) {
        return read(request, () -> Map.of("items", catalog.routes()));
    }

    @GetMapping("/sandbox-policies")
    public Mono<CatalogPage<Map<String, Object>>> sandboxPolicies(ServerHttpRequest request) {
        return read(
                request,
                () -> {
                    if (!access.agentTasksEnabled())
                        throw new ApiProblem(404, "AGENT_TASKS_DISABLED");
                    var items =
                            sandboxPolicies.policies().stream()
                                    .map(
                                            policy ->
                                                    Map.<String, Object>of(
                                                            "policy",
                                                            policy,
                                                            "toolContract",
                                                            sandboxPolicies.contract(policy)))
                                    .toList();
                    return new CatalogPage<>(items, null);
                });
    }

    @GetMapping("/model-bindings")
    public Mono<CatalogPage<ModelBinding>> models(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> catalog.models(limit, cursor));
    }

    @PutMapping("/model-bindings/{id}")
    public Mono<org.streamagent.domain.model.ExecutionSelection.ModelBinding> model(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestBody org.streamagent.domain.model.ExecutionSelection.ModelBinding body) {
        return write(
                request,
                actor -> {
                    if (!id.equals(body.id())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
                    return catalog.save(body, actor);
                });
    }

    @GetMapping("/execution-profiles")
    public Mono<CatalogPage<ExecutionProfile>> profiles(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> catalog.profiles(limit, cursor));
    }

    @PutMapping("/execution-profiles/{id}")
    public Mono<org.streamagent.domain.model.ExecutionSelection.ExecutionProfile> profile(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestBody org.streamagent.domain.model.ExecutionSelection.ExecutionProfile body) {
        return write(
                request,
                actor -> {
                    if (!id.equals(body.id())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
                    return catalog.save(body, actor);
                });
    }

    @PutMapping("/clients/{id}")
    public Mono<ApiAccess.Client> save(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestBody ApiAccess.Client body) {
        return write(
                request,
                actor -> {
                    if (!id.equals(body.id())) throw new ApiProblem(400, "CLIENT_ID_MISMATCH");
                    return access.save(body, actor);
                });
    }

    @GetMapping("/clients/{id}/tasks")
    public Mono<Map<String, Object>> tasks(ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> Map.of("items", tasks.recent(id)));
    }

    @GetMapping("/clients/{id}/usage")
    public Mono<Map<String, Object>> usage(ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> tasks.usage(id));
    }

    @GetMapping("/clients/{id}/keys")
    public Mono<ApiAccess.KeyPage> keys(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> access.keys(id, limit, cursor));
    }

    @PostMapping("/clients/{id}/keys")
    public Mono<ApiAccess.Issued> issue(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestBody ApiAccess.KeyRequest body) {
        return write(request, actor -> access.issue(id, body, actor));
    }

    @DeleteMapping("/clients/{id}/keys/{key}")
    public Mono<Map<String, Boolean>> revoke(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String key) {
        return write(
                request,
                actor -> {
                    access.revoke(id, key, actor);
                    return Map.of("revoked", true);
                });
    }

    @GetMapping("/capabilities")
    public Mono<CatalogPage<Map<String, Object>>> capabilities(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> access.adminCapabilities(limit, cursor, null));
    }

    @PostMapping("/capabilities")
    public Mono<ApiAccess.Definition> capability(
            ServerHttpRequest request,
            @RequestBody ApiAccess.Capability body,
            @RequestParam(required = false) Long expectedAgentRevision) {
        return write(request, actor -> access.register(body, actor, expectedAgentRevision));
    }

    @PostMapping("/capabilities/validate")
    public Mono<ApiAccess.PublicationCheck> validateCapability(
            ServerHttpRequest request,
            @RequestBody ApiAccess.Capability body,
            @RequestParam(required = false) Long expectedAgentRevision) {
        return write(
                request, actor -> access.previewPublication(body, null, expectedAgentRevision));
    }

    public record AgentTaskPublication(
            ApiAccess.Capability capability, AgentTaskPolicy agentTaskPolicy) {
        public AgentTaskPublication {
            if (capability == null || agentTaskPolicy == null)
                throw new IllegalArgumentException("capability and agentTaskPolicy required");
        }
    }

    @GetMapping("/agent-capabilities")
    public Mono<CatalogPage<Map<String, Object>>> agentCapabilities(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(
                request,
                () -> {
                    if (!access.agentTasksEnabled())
                        throw new ApiProblem(404, "AGENT_TASKS_DISABLED");
                    return access.adminCapabilities(limit, cursor, 2);
                });
    }

    @PostMapping("/agent-capabilities")
    public Mono<ApiAccess.Definition> agentCapability(
            ServerHttpRequest request,
            @RequestBody AgentTaskPublication body,
            @RequestParam(required = false) Long expectedAgentRevision) {
        return write(
                request,
                actor ->
                        access.registerAgentTask(
                                body.capability(),
                                body.agentTaskPolicy(),
                                actor,
                                expectedAgentRevision));
    }

    @PostMapping("/agent-capabilities/validate")
    public Mono<ApiAccess.PublicationCheck> validateAgentCapability(
            ServerHttpRequest request,
            @RequestBody AgentTaskPublication body,
            @RequestParam(required = false) Long expectedAgentRevision) {
        return write(
                request,
                actor ->
                        access.previewPublication(
                                body.capability(), body.agentTaskPolicy(), expectedAgentRevision));
    }

    public record State(boolean enabled) {}

    @PutMapping("/capabilities/{id}/versions/{version}")
    public Mono<Map<String, Boolean>> capabilityState(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String version,
            @RequestBody State body) {
        return write(
                request,
                actor -> {
                    access.enableCapability(id, version, body.enabled(), actor);
                    return Map.of("enabled", body.enabled());
                });
    }
}
