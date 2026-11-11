package org.streamagent.gateway.context;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.context.Retriever;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.Supplier;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/sessions/{session}")
public class ContextController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.SessionSecurity security;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.TenantGovernance governance;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.persistence.ModelRouteJournal routes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.routing.ConversationPreflight preflight;

    private final DurableStore store;
    private final DatabaseTasks tasks;
    private final KnowledgeService knowledge;
    private final MemoryService memory;
    private final ContextService context;
    private final org.streamagent.infrastructure.persistence.ToolLedger tools;
    private final org.streamagent.infrastructure.observability.TaskMetrics metrics;

    public ContextController(
            DurableStore store,
            DatabaseTasks tasks,
            KnowledgeService knowledge,
            MemoryService memory,
            ContextService context,
            org.streamagent.infrastructure.persistence.ToolLedger tools,
            org.streamagent.infrastructure.observability.TaskMetrics metrics) {
        this.tools = tools;
        this.metrics = metrics;
        this.store = store;
        this.tasks = tasks;
        this.knowledge = knowledge;
        this.memory = memory;
        this.context = context;
    }

    private <T> Mono<T> authorized(String session, String token, String stream, Supplier<T> work) {
        return tasks.call(
                () -> {
                    try {
                        return governance.session(
                                session,
                                () ->
                                        store.sessionTransaction(
                                                session,
                                                () -> {
                                                    store.authenticate(
                                                            session,
                                                            token.replaceFirst("^Bearer ", ""),
                                                            stream);
                                                    try {
                                                        return work.get();
                                                    } catch (DurableStore.ProtocolException ex) {
                                                        throw new ResponseStatusException(
                                                                HttpStatus.FORBIDDEN);
                                                    } catch (KnowledgeService.Conflict ex) {
                                                        throw new ResponseStatusException(
                                                                HttpStatus.CONFLICT,
                                                                "document_changed");
                                                    } catch (KnowledgeService.Missing ex) {
                                                        throw new ResponseStatusException(
                                                                HttpStatus.NOT_FOUND,
                                                                "document_not_found");
                                                    } catch (KnowledgeService.OriginalRequired ex) {
                                                        throw new ResponseStatusException(
                                                                HttpStatus.UNPROCESSABLE_ENTITY,
                                                                "original_document_required");
                                                    } catch (IllegalArgumentException ex) {
                                                        throw new ResponseStatusException(
                                                                HttpStatus.BAD_REQUEST,
                                                                "invalid context request");
                                                    }
                                                }));
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }

    @GetMapping("/runs/{run}/preflight")
    public Mono<Map<String, Object>> preflight(
            @PathVariable String session,
            @PathVariable String run,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    if (preflight == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                    return preflight.read(session, run);
                });
    }

    @GetMapping("/runs/{run}/routing")
    public Mono<Map<String, Object>> routing(
            @PathVariable String session,
            @PathVariable String run,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    if (routes == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                    return routes.read(session, run);
                });
    }

    @GetMapping("/runs/{run}/recovery")
    public Mono<DurableStore.RecoveryAssessment> recovery(
            @PathVariable String session,
            @PathVariable String run,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    return store.recoveryAssessment(session, run);
                });
    }

    public record Document(String title, String source, String content) {}

    public record DocumentImport(
            String title, String source, String format, String content_base64) {}

    public record DocumentReplacement(
            Long expected_revision,
            String title,
            String source,
            String content,
            String format,
            KnowledgeService.IndexSpec index) {}

    public record DocumentRebuild(Long expected_revision, KnowledgeService.IndexSpec index) {}

    @GetMapping("/runs/{run}/history")
    public Mono<Map<String, Object>> history(
            @PathVariable String session,
            @PathVariable String run,
            @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "100") int limit,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    return store.executionHistory(session, run, after, limit);
                });
    }

    public record Search(String query, Integer top_k) {}

    public record Fact(String text, Double importance, Long ttl_seconds) {}

    @PostMapping("/knowledge")
    public Mono<Map<String, Object>> ingest(
            @PathVariable String session,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream,
            @RequestBody Document document) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:write");
                    return knowledge.ingest(
                            session,
                            document.title(),
                            document.source() == null ? "" : document.source(),
                            document.content());
                });
    }

    @PostMapping("/knowledge/import")
    public Mono<Map<String, Object>> importDocument(
            @PathVariable String session,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream,
            @RequestBody DocumentImport document) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:write");
                    return knowledge.importDocument(
                            session,
                            document.title(),
                            document.source() == null ? "" : document.source(),
                            document.format(),
                            document.content_base64());
                });
    }

    @PutMapping("/knowledge/{document}")
    public Mono<Map<String, Object>> replaceDocument(
            @PathVariable String session,
            @PathVariable String document,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream,
            @RequestBody DocumentReplacement body) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:write");
                    return knowledge.replace(
                            session,
                            document,
                            revision(body.expected_revision()),
                            body.title(),
                            body.source() == null ? "" : body.source(),
                            body.content(),
                            body.format(),
                            body.index());
                });
    }

    @PostMapping("/knowledge/{document}/rebuild")
    public Mono<Map<String, Object>> rebuildDocument(
            @PathVariable String session,
            @PathVariable String document,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream,
            @RequestBody DocumentRebuild body) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:write");
                    return knowledge.rebuild(
                            session, document, revision(body.expected_revision()), body.index());
                });
    }

    private static long revision(Long value) {
        if (value == null) throw new IllegalArgumentException("expected revision required");
        return value;
    }

    @GetMapping("/knowledge")
    public Mono<List<Map<String, Object>>> documents(
            @PathVariable String session,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:read");
                    return knowledge.list(session);
                });
    }

    @DeleteMapping("/knowledge/{document}")
    public Mono<Map<String, Boolean>> deleteDocument(
            @PathVariable String session,
            @PathVariable String document,
            @RequestParam(required = false) Long expected_revision,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:write");
                    return Map.of(
                            "deleted", knowledge.delete(session, document, expected_revision));
                });
    }

    @PostMapping("/knowledge/search")
    public Mono<List<Retriever.Hit>> search(
            @PathVariable String session,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream,
            @RequestBody Search search) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "knowledge:read");
                    return knowledge.retrieve(
                            session,
                            search.query(),
                            search.top_k() == null ? 4 : search.top_k(),
                            4000);
                });
    }

    @PutMapping("/memory/{key}")
    public Mono<MemoryService.Memory> putMemory(
            @PathVariable String session,
            @PathVariable String key,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream,
            @RequestBody Fact fact) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "memory:write");
                    return memory.put(
                            session, key, fact.text(), fact.importance(), fact.ttl_seconds());
                });
    }

    @GetMapping("/memory")
    public Mono<List<MemoryService.Memory>> memories(
            @PathVariable String session,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "memory:read");
                    return memory.list(session);
                });
    }

    @DeleteMapping("/memory/{key}")
    public Mono<Map<String, Boolean>> forget(
            @PathVariable String session,
            @PathVariable String key,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "memory:write");
                    return Map.of("deleted", memory.delete(session, key));
                });
    }

    @GetMapping("/runs/{run}/context")
    public Mono<Map<String, Object>> audit(
            @PathVariable String session,
            @PathVariable String run,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    return context.audit(session, run);
                });
    }

    @GetMapping("/runs/{run}/tools")
    public Mono<List<Map<String, Object>>> toolCalls(
            @PathVariable String session,
            @PathVariable String run,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    return tools.calls(session, run);
                });
    }

    @GetMapping("/runs/{run}/steps")
    public Mono<List<Map<String, Object>>> steps(
            @PathVariable String session,
            @PathVariable String run,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        return authorized(
                session,
                token,
                stream,
                () -> {
                    security.require(session, "runs:read");
                    return metrics.steps(session, run);
                });
    }
}
