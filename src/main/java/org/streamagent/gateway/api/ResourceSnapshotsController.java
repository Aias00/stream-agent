package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.resources.ResourceSnapshots;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/v1/resource-snapshots")
public final class ResourceSnapshotsController {
    private final DatabaseTasks database;
    private final ApiTransport transport;
    private final ApiAccess access;
    private final ResourceSnapshots snapshots;

    public ResourceSnapshotsController(
            DatabaseTasks database,
            ApiTransport transport,
            ApiAccess access,
            ResourceSnapshots snapshots) {
        this.database = database;
        this.transport = transport;
        this.access = access;
        this.snapshots = snapshots;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> create(ServerHttpRequest request, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "context:write");
                    var keys = request.getHeaders().get("Idempotency-Key");
                    if (keys == null || keys.size() != 1)
                        throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                    if (raw == null || raw.length > 16384)
                        throw new ApiProblem(413, "INPUT_TOO_LARGE");
                    final String text;
                    try {
                        text =
                                java.nio.charset.StandardCharsets.UTF_8
                                        .newDecoder()
                                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                                        .decode(java.nio.ByteBuffer.wrap(raw))
                                        .toString();
                    } catch (java.nio.charset.CharacterCodingException invalid) {
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    }
                    var body = ExecutionApiJson.parse(text, 16384);
                    if (!body.isObject()
                            || body.size() != 3
                            || !body.path("source_id").isTextual()
                            || !body.path("version").isTextual()
                            || !body.path("paths").isArray()
                            || body.path("paths").size() > 5)
                        throw new ApiProblem(400, "INVALID_RESOURCE_SNAPSHOT");
                    var paths = new ArrayList<String>();
                    for (var path : body.path("paths")) {
                        if (!path.isTextual())
                            throw new ApiProblem(400, "INVALID_RESOURCE_SNAPSHOT");
                        paths.add(path.textValue());
                    }
                    try {
                        return snapshots.create(
                                caller,
                                keys.getFirst(),
                                new ResourceSnapshots.Request(
                                        body.path("source_id").textValue(),
                                        body.path("version").textValue(),
                                        paths));
                    } catch (IllegalArgumentException invalid) {
                        throw new ApiProblem(422, "RESOURCE_VERSION_OR_CONTENT_UNAVAILABLE");
                    } catch (IllegalStateException unavailable) {
                        throw new ApiProblem(503, "RESOURCE_PREPARATION_UNAVAILABLE");
                    }
                });
    }
}
