package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

/** Administrator-controlled limits for identities asserted by an application backend. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/admin/console/integrations/clients/{id}/business-tenant-policy")
public final class BusinessTenantsAdminController {
    private static final ObjectMapper JSON =
            com.fasterxml.jackson.databind.json.JsonMapper.builder()
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .build();
    private final ApplicationTenants tenants;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public BusinessTenantsAdminController(
            ApplicationTenants tenants,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport) {
        this.tenants = tenants;
        this.admin = admin;
        this.database = database;
        this.transport = transport;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping
    public Mono<ApplicationTenants.Policy> get(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return tenants.get(id);
                });
    }

    @PutMapping
    public Mono<ApplicationTenants.Policy> put(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return database.call(
                () -> {
                    transport.require(request);
                    var actor = admin.authenticate(request, true).actor();
                    var tree = ExecutionApiJson.parse(raw, 16384);
                    final ApplicationTenants.Policy policy;
                    try {
                        policy = JSON.treeToValue(tree, ApplicationTenants.Policy.class);
                    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    }
                    return tenants.save(id, policy, actor);
                });
    }
}
