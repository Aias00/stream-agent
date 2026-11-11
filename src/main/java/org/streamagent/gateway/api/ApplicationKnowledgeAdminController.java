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

import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import java.util.function.*;

/** Application RAG policy is administered separately from task invocation credentials. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/admin/console/integrations/clients/{clientId}")
public final class ApplicationKnowledgeAdminController {
    private static final ObjectMapper JSON =
            com.fasterxml.jackson.databind.json.JsonMapper.builder()
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .build();
    private final ApplicationKnowledge knowledge;
    private final ApiAccess access;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public ApplicationKnowledgeAdminController(
            ApplicationKnowledge knowledge,
            ApiAccess access,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport) {
        this.knowledge = knowledge;
        this.access = access;
        this.admin = admin;
        this.database = database;
        this.transport = transport;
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

    private static <T> T parse(byte[] raw, int maxBytes, Class<T> type) {
        if (raw == null || raw.length > maxBytes) throw new ApiProblem(413, "INPUT_TOO_LARGE");
        final String text;
        try {
            text =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(raw))
                            .toString();
        } catch (CharacterCodingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
        var tree = ExecutionApiJson.parse(text, maxBytes);
        try {
            return JSON.treeToValue(tree, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    @GetMapping("/knowledge-bases")
    public Mono<Map<String, Object>> libraries(
            ServerHttpRequest request, @PathVariable String clientId) {
        return read(request, () -> Map.of("items", knowledge.libraries(clientId)));
    }

    @PutMapping("/knowledge-bases/{id}")
    public Mono<ApplicationKnowledge.Library> library(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @PathVariable String id,
            @RequestBody byte[] raw) {
        return write(
                request,
                actor -> {
                    var value = parse(raw, 16384, ApplicationKnowledge.Library.class);
                    if (!id.equals(value.id())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
                    return knowledge.saveLibrary(clientId, value, actor);
                });
    }

    public record DocumentRequest(
            long expectedRevision, ApplicationKnowledge.DocumentInput document) {
        public DocumentRequest {
            if (expectedRevision < 1 || document == null)
                throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    @GetMapping("/knowledge-bases/{id}/documents")
    public Mono<Map<String, Object>> documents(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @PathVariable String id,
            @RequestParam(defaultValue = "") String businessTenant,
            @RequestParam(defaultValue = "") String businessSubject) {
        return read(
                request,
                () ->
                        Map.of(
                                "items",
                                knowledge.documents(
                                        clientId, id, businessTenant, businessSubject)));
    }

    @PostMapping("/knowledge-bases/{id}/documents")
    public Mono<Map<String, Object>> ingest(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @PathVariable String id,
            @RequestBody byte[] raw) {
        return write(
                request,
                actor -> {
                    var value = parse(raw, 1024 * 1024, DocumentRequest.class);
                    return knowledge.ingest(
                            clientId, id, value.expectedRevision(), value.document(), actor);
                });
    }

    @DeleteMapping("/knowledge-bases/{id}/documents/{document}")
    public Mono<Map<String, Object>> delete(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @PathVariable String id,
            @PathVariable String document,
            @RequestParam long revision) {
        return write(
                request,
                actor -> {
                    if (revision < 1) throw new ApiProblem(400, "INVALID_REQUEST");
                    return knowledge.deleteDocument(clientId, id, document, revision, actor);
                });
    }

    @GetMapping("/retrieval-profiles")
    public Mono<Map<String, Object>> profiles(
            ServerHttpRequest request, @PathVariable String clientId) {
        return read(request, () -> Map.of("items", knowledge.profiles(clientId)));
    }

    @PostMapping("/retrieval-profiles")
    public Mono<ApplicationKnowledge.Profile> publish(
            ServerHttpRequest request, @PathVariable String clientId, @RequestBody byte[] raw) {
        return write(
                request,
                actor -> {
                    var value = parse(raw, 16384, ApplicationKnowledge.Profile.class);
                    if (!access.client(clientId).id().equals(value.clientId()))
                        throw new ApiProblem(400, "CLIENT_ID_MISMATCH");
                    return knowledge.publishProfile(value, actor);
                });
    }

    public record State(boolean enabled) {}

    @PutMapping("/retrieval-profiles/{id}/versions/{revision}")
    public Mono<Map<String, Boolean>> state(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @PathVariable String id,
            @PathVariable long revision,
            @RequestBody byte[] raw) {
        return write(
                request,
                actor -> {
                    var value = parse(raw, 1024, State.class);
                    knowledge.setProfileEnabled(
                            new ApplicationKnowledge.Ref(
                                    access.client(clientId).id(), id, revision),
                            value.enabled(),
                            actor);
                    return Map.of("enabled", value.enabled());
                });
    }
}
