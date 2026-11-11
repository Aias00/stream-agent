package org.streamagent.gateway.admin;

import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.ExecutionSelection.ModelBinding;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Model references are platform control-plane resources, also available without application APIs.
 */
@RestController
@EnabledRole("gateway")
@RequestMapping("/api/admin/console")
public final class ModelBindingsController {
    private final ExecutionCatalog catalog;
    private final DatabaseTasks database;
    private final AdminSecurity admin;

    public ModelBindingsController(
            ExecutionCatalog catalog, DatabaseTasks database, AdminSecurity admin) {
        this.catalog = catalog;
        this.database = database;
        this.admin = admin;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping("/providers")
    public Mono<Map<String, Object>> providers(ServerHttpRequest request) {
        return database.call(
                () -> {
                    admin.authenticate(request, false);
                    return Map.of("items", catalog.providers());
                });
    }

    @GetMapping("/provider-bindings")
    public Mono<CatalogPage<ExecutionCatalog.ProviderBinding>> providerBindings(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return database.call(
                () -> {
                    admin.authenticate(request, false);
                    return catalog.providerBindings(limit, cursor);
                });
    }

    @PutMapping("/provider-bindings/{id}")
    public Mono<ExecutionCatalog.ProviderBinding> providerBinding(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return database.call(
                () -> {
                    var actor = admin.authenticate(request, true).actor();
                    var body = catalog.providerBindingRequest(raw);
                    if (!id.equals(body.id())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
                    return catalog.save(body, actor);
                });
    }

    @GetMapping("/model-bindings")
    public Mono<CatalogPage<ModelBinding>> bindings(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return database.call(
                () -> {
                    admin.authenticate(request, false);
                    return catalog.models(limit, cursor);
                });
    }

    @GetMapping("/model-routes")
    public Mono<Map<String, Object>> routes(ServerHttpRequest request) {
        return database.call(
                () -> {
                    admin.authenticate(request, false);
                    return Map.of("items", catalog.routes());
                });
    }

    @PutMapping("/model-bindings/{id}")
    public Mono<ModelBinding> save(
            ServerHttpRequest request, @PathVariable String id, @RequestBody ModelBinding body) {
        return database.call(
                () -> {
                    var actor = admin.authenticate(request, true).actor();
                    if (!id.equals(body.id())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
                    return catalog.save(body, actor);
                });
    }
}
