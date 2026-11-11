package org.streamagent.gateway.security;

import org.springframework.core.io.buffer.*;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.ScimAccess;
import org.streamagent.domain.security.ScimMutationLimits;
import org.streamagent.domain.security.ScimProtocol;
import org.streamagent.domain.security.ScimRequests;
import org.streamagent.domain.security.ScimUsers;
import org.streamagent.domain.security.UserLoginSettings;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/scim/v2/{tenant}")
public final class ScimController {
    private static final MediaType SCIM = MediaType.parseMediaType("application/scim+json");
    private final ScimUsers users;
    private final ScimRequests requests;
    private final DatabaseTasks tasks;
    private final UserLoginSettings login;

    @org.springframework.beans.factory.annotation.Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @org.springframework.beans.factory.annotation.Autowired private ScimMutationLimits mutations;

    public ScimController(
            ScimUsers users, ScimRequests requests, DatabaseTasks tasks, UserLoginSettings login) {
        this.users = users;
        this.requests = requests;
        this.tasks = tasks;
        this.login = login;
    }

    @RequestMapping({"/Users", "/Users/{id}"})
    public Mono<ResponseEntity<Object>> users(
            @PathVariable String tenant,
            @PathVariable(required = false) String id,
            ServerHttpRequest request) {
        return handle(
                tenant,
                request,
                permit -> {
                    var method = request.getMethod();
                    var headers = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
                    String base = base(tenant);
                    if (method == HttpMethod.GET) {
                        query(
                                request,
                                Set.of(
                                        "filter",
                                        "startIndex",
                                        "count",
                                        "attributes",
                                        "excludedAttributes"));
                        project(Map.of(), request);
                        return tasks.call(
                                () ->
                                        permit.run(
                                                () -> {
                                                    if (id != null) {
                                                        if (request.getQueryParams()
                                                                        .containsKey("filter")
                                                                || request.getQueryParams()
                                                                        .containsKey("startIndex")
                                                                || request.getQueryParams()
                                                                        .containsKey("count"))
                                                            throw new ScimProtocol.Invalid(
                                                                    400, "invalidValue");
                                                        var user = users.get(tenant, headers, id);
                                                        return resource(200, user, base, request);
                                                    }
                                                    var page =
                                                            users.list(
                                                                    tenant,
                                                                    headers,
                                                                    param(request, "filter"),
                                                                    integer(
                                                                            request,
                                                                            "startIndex",
                                                                            1),
                                                                    integer(request, "count", 100));
                                                    return ok(
                                                            Map.of(
                                                                    "schemas",
                                                                    List.of(ScimProtocol.LIST),
                                                                    "totalResults",
                                                                    page.total(),
                                                                    "startIndex",
                                                                    page.startIndex(),
                                                                    "itemsPerPage",
                                                                    page.users().size(),
                                                                    "Resources",
                                                                    page.users().stream()
                                                                            .map(
                                                                                    u ->
                                                                                            project(
                                                                                                    ScimProtocol
                                                                                                            .resource(
                                                                                                                    u,
                                                                                                                    base),
                                                                                                    request))
                                                                            .toList()));
                                                }));
                    }
                    query(request, Set.of());
                    if (method == HttpMethod.DELETE && id != null) {
                        long version =
                                ScimProtocol.version(
                                        request.getHeaders().get(HttpHeaders.IF_MATCH));
                        return tasks.call(
                                () ->
                                        permit.run(
                                                () -> {
                                                    mutations.admit(tenant, headers);
                                                    users.deleteDocument(
                                                            tenant, headers, id, version);
                                                    return ResponseEntity.noContent()
                                                            .<Object>build();
                                                }));
                    }
                    if (method == HttpMethod.POST && id == null)
                        return body(request)
                                .flatMap(
                                        value ->
                                                tasks.call(
                                                        () ->
                                                                permit.run(
                                                                        () -> {
                                                                            mutations.admit(
                                                                                    tenant,
                                                                                    headers);
                                                                            return resource(
                                                                                    201,
                                                                                    users.create(
                                                                                            tenant,
                                                                                            headers,
                                                                                            ScimProtocol
                                                                                                    .draft(
                                                                                                            value,
                                                                                                            null)),
                                                                                    base,
                                                                                    request);
                                                                        })));
                    if ((method == HttpMethod.PUT || method == HttpMethod.PATCH) && id != null) {
                        long version =
                                ScimProtocol.version(
                                        request.getHeaders().get(HttpHeaders.IF_MATCH));
                        return body(request)
                                .flatMap(
                                        value ->
                                                tasks.call(
                                                        () ->
                                                                permit.run(
                                                                        () -> {
                                                                            mutations.admit(
                                                                                    tenant,
                                                                                    headers);
                                                                            return resource(
                                                                                    200,
                                                                                    users.document(
                                                                                            tenant,
                                                                                            headers,
                                                                                            id,
                                                                                            version,
                                                                                            value,
                                                                                            method
                                                                                                    == HttpMethod
                                                                                                            .PATCH),
                                                                                    base,
                                                                                    request);
                                                                        })));
                    }
                    throw new ScimProtocol.Invalid(405, "");
                });
    }

    @GetMapping("/ServiceProviderConfig")
    public Mono<ResponseEntity<Object>> configuration(
            @PathVariable String tenant, ServerHttpRequest request) {
        return handle(
                tenant,
                request,
                permit -> {
                    query(request, Set.of());
                    return Mono.just(
                            ok(
                                    Map.of(
                                            "schemas",
                                            List.of(
                                                    "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"),
                                            "patch",
                                            Map.of("supported", true),
                                            "bulk",
                                            Map.of(
                                                    "supported",
                                                    false,
                                                    "maxOperations",
                                                    0,
                                                    "maxPayloadSize",
                                                    0),
                                            "filter",
                                            Map.of("supported", true, "maxResults", 100),
                                            "changePassword",
                                            Map.of("supported", false),
                                            "sort",
                                            Map.of("supported", false),
                                            "etag",
                                            Map.of("supported", true),
                                            "authenticationSchemes",
                                            List.of(
                                                    Map.of(
                                                            "name",
                                                            "Tenant provisioning token",
                                                            "type",
                                                            "oauthbearertoken",
                                                            "description",
                                                            "Independent tenant-scoped provisioning"
                                                                    + " credential",
                                                            "primary",
                                                            true)))));
                });
    }

    @GetMapping({"/ResourceTypes", "/ResourceTypes/{name}"})
    public Mono<ResponseEntity<Object>> resourceTypes(
            @PathVariable String tenant,
            @PathVariable(required = false) String name,
            ServerHttpRequest request) {
        return handle(
                tenant,
                request,
                permit -> {
                    query(request, Set.of());
                    if (name != null && !name.equals("User"))
                        throw new ScimProtocol.Invalid(404, "");
                    var type =
                            Map.of(
                                    "schemas",
                                    List.of("urn:ietf:params:scim:schemas:core:2.0:ResourceType"),
                                    "id",
                                    "User",
                                    "name",
                                    "User",
                                    "endpoint",
                                    "/Users",
                                    "schema",
                                    ScimProtocol.USER,
                                    "schemaExtensions",
                                    List.of(Map.of("schema", ScimProtocol.OIDC, "required", true)));
                    return Mono.just(ok(name == null ? list(List.of(type)) : type));
                });
    }

    @GetMapping({"/Schemas", "/Schemas/{schema}"})
    public Mono<ResponseEntity<Object>> schemas(
            @PathVariable String tenant,
            @PathVariable(required = false) String schema,
            ServerHttpRequest request) {
        return handle(
                tenant,
                request,
                permit -> {
                    query(request, Set.of());
                    var core =
                            schema(
                                    ScimProtocol.USER,
                                    "User",
                                    List.of(
                                            attribute(
                                                    "userName",
                                                    "string",
                                                    true,
                                                    "readWrite",
                                                    false,
                                                    "server"),
                                            attribute(
                                                    "displayName",
                                                    "string",
                                                    false,
                                                    "readWrite",
                                                    false,
                                                    "none"),
                                            attribute(
                                                    "active",
                                                    "boolean",
                                                    false,
                                                    "readWrite",
                                                    false,
                                                    "none"),
                                            attribute(
                                                    "externalId",
                                                    "string",
                                                    false,
                                                    "readWrite",
                                                    true,
                                                    "none")));
                    var extension =
                            schema(
                                    ScimProtocol.OIDC,
                                    "OIDC identity",
                                    List.of(
                                            attribute(
                                                    "subject",
                                                    "string",
                                                    true,
                                                    "immutable",
                                                    true,
                                                    "none")));
                    if (schema == null) return Mono.just(ok(list(List.of(core, extension))));
                    if (schema.equals(ScimProtocol.USER)) return Mono.just(ok(core));
                    if (schema.equals(ScimProtocol.OIDC)) return Mono.just(ok(extension));
                    throw new ScimProtocol.Invalid(404, "");
                });
    }

    @RequestMapping("/**")
    public Mono<ResponseEntity<Object>> unknown(
            @PathVariable String tenant, ServerHttpRequest request) {
        return handle(tenant, request, permit -> Mono.error(new ScimProtocol.Invalid(404, "")));
    }

    private Mono<ResponseEntity<Object>> handle(
            String tenant,
            ServerHttpRequest request,
            Function<ScimRequests.Permit, Mono<ResponseEntity<Object>>> operation) {
        return requests.call(tenant, request.getHeaders().get(HttpHeaders.AUTHORIZATION), operation)
                .map(
                        response -> {
                            var headers = new HttpHeaders();
                            headers.putAll(response.getHeaders());
                            headers.setCacheControl("no-store");
                            headers.setPragma("no-cache");
                            headers.set("X-Content-Type-Options", "nosniff");
                            return new ResponseEntity<>(
                                    response.getBody(), headers, response.getStatusCode());
                        })
                .onErrorResume(failure -> Mono.just(error(failure)))
                .doOnNext(
                        response -> {
                            int status = response.getStatusCode().value();
                            String outcome =
                                    status < 300
                                            ? "success"
                                            : switch (status) {
                                                case 401 -> "unauthorized";
                                                case 404 -> "not_found";
                                                case 409, 412 -> "conflict";
                                                case 429 -> "limited";
                                                case 503 -> "busy";
                                                default -> status < 500 ? "invalid" : "unavailable";
                                            };
                            meters.counter("agent.scim.http.responses", "outcome", outcome)
                                    .increment();
                        });
    }

    private Mono<com.fasterxml.jackson.databind.JsonNode> body(ServerHttpRequest request) {
        var type = request.getHeaders().getContentType();
        if (type == null
                || !(type.isCompatibleWith(SCIM)
                        || type.isCompatibleWith(MediaType.APPLICATION_JSON)))
            throw new ScimProtocol.Invalid(415, "");
        if (request.getHeaders().getContentLength() > 32768)
            throw new ScimProtocol.Invalid(413, "");
        return DataBufferUtils.join(request.getBody(), 32768)
                .map(
                        buffer -> {
                            try {
                                byte[] bytes = new byte[buffer.readableByteCount()];
                                buffer.read(bytes);
                                return ScimProtocol.parse(bytes);
                            } finally {
                                DataBufferUtils.release(buffer);
                            }
                        })
                .switchIfEmpty(Mono.error(new ScimProtocol.Invalid(400, "invalidSyntax")))
                .timeout(Duration.ofSeconds(5))
                .onErrorMap(DataBufferLimitException.class, f -> new ScimProtocol.Invalid(413, ""))
                .onErrorMap(
                        java.util.concurrent.TimeoutException.class,
                        f -> new ScimProtocol.Invalid(408, ""));
    }

    private static int integer(ServerHttpRequest request, String name, int fallback) {
        String value = param(request, name);
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException failure) {
            throw new ScimProtocol.Invalid(400, "invalidValue");
        }
    }

    private static String param(ServerHttpRequest request, String name) {
        return request.getQueryParams().getFirst(name);
    }

    private static void query(ServerHttpRequest request, Set<String> supported) {
        request.getQueryParams()
                .forEach(
                        (key, values) -> {
                            if (!supported.contains(key) || values.size() != 1)
                                throw new ScimProtocol.Invalid(400, "invalidValue");
                        });
    }

    private String base(String tenant) {
        return login.publicOrigin() + "/api/scim/v2/" + tenant;
    }

    private static ResponseEntity<Object> ok(Object body) {
        return ResponseEntity.ok().contentType(SCIM).body(body);
    }

    private static Map<String, Object> list(List<?> resources) {
        return Map.of(
                "schemas",
                List.of(ScimProtocol.LIST),
                "totalResults",
                resources.size(),
                "startIndex",
                1,
                "itemsPerPage",
                resources.size(),
                "Resources",
                resources);
    }

    private static Map<String, Object> schema(String id, String name, List<?> attributes) {
        return Map.of(
                "schemas",
                List.of("urn:ietf:params:scim:schemas:core:2.0:Schema"),
                "id",
                id,
                "name",
                name,
                "attributes",
                attributes);
    }

    private static Map<String, Object> attribute(
            String name,
            String type,
            boolean required,
            String mutability,
            boolean exact,
            String uniqueness) {
        return Map.of(
                "name",
                name,
                "type",
                type,
                "multiValued",
                false,
                "required",
                required,
                "mutability",
                mutability,
                "returned",
                "default",
                "caseExact",
                exact,
                "uniqueness",
                uniqueness);
    }

    private static ResponseEntity<Object> resource(
            int status, ScimUsers.User user, String base, ServerHttpRequest request) {
        return ResponseEntity.status(status)
                .contentType(SCIM)
                .eTag(ScimProtocol.etag(user.revision()))
                .location(URI.create(base + "/Users/" + user.id()))
                .body(project(ScimProtocol.resource(user, base), request));
    }

    private static Map<String, Object> project(
            Map<String, Object> resource, ServerHttpRequest request) {
        String selected = param(request, "attributes"),
                excluded = param(request, "excludedAttributes");
        if (selected != null && excluded != null)
            throw new ScimProtocol.Invalid(400, "invalidValue");
        if (selected == null && excluded == null) return resource;
        String value = selected != null ? selected : excluded;
        if (value.length() > 1024) throw new ScimProtocol.Invalid(400, "invalidValue");
        var keys = new HashSet<String>();
        for (String path : value.split(",", -1)) {
            String key = path.trim().toLowerCase(Locale.ROOT);
            if (key.isEmpty()) throw new ScimProtocol.Invalid(400, "invalidValue");
            keys.add(key);
        }
        var result = new LinkedHashMap<String, Object>();
        resource.forEach(
                (key, v) -> {
                    boolean match =
                            keys.contains(key.toLowerCase(Locale.ROOT))
                                    || key.equals(ScimProtocol.OIDC)
                                            && keys.contains(
                                                    ScimProtocol.OIDC.toLowerCase(Locale.ROOT)
                                                            + ":subject");
                    if (Set.of("id", "schemas").contains(key)
                            || (selected != null ? match : !match)) result.put(key, v);
                });
        return result;
    }

    private static ResponseEntity<Object> error(Throwable failure) {
        int status = 500;
        String type = "";
        if (failure instanceof ScimProtocol.Invalid invalid) {
            status = invalid.status;
            type = invalid.type;
        } else if (failure instanceof ScimAccess.Rejected rejected) status = rejected.status;
        else if (failure instanceof ScimUsers.Rejected rejected) {
            status = rejected.status;
            type = Set.of("mutability", "uniqueness").contains(rejected.code) ? rejected.code : "";
        } else if (failure instanceof UserLogins.Conflict) {
            status = 409;
            type = "uniqueness";
        } else if (failure instanceof UserLogins.Missing
                || failure instanceof OrganizationAccess.Missing) status = 404;
        else if (failure instanceof IllegalArgumentException) {
            status = 400;
            type = "invalidValue";
        } else if (failure instanceof DatabaseTasks.Rejected
                || failure instanceof org.springframework.jdbc.CannotGetJdbcConnectionException
                || failure
                        instanceof org.springframework.transaction.CannotCreateTransactionException)
            status = 503;
        var body = new LinkedHashMap<String, Object>();
        body.put("schemas", List.of(ScimProtocol.ERROR));
        body.put("status", Integer.toString(status));
        body.put("detail", "The SCIM request could not be completed.");
        if (!type.isEmpty()) body.put("scimType", type);
        var response =
                ResponseEntity.status(status)
                        .contentType(SCIM)
                        .cacheControl(CacheControl.noStore())
                        .header("Pragma", "no-cache")
                        .header("X-Content-Type-Options", "nosniff");
        if (status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        if (status == 429 || status == 503)
            response.header(HttpHeaders.RETRY_AFTER, status == 429 ? "60" : "1");
        return response.body(body);
    }
}
