package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.*;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:context-integration;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.context.max-characters=6000"
        })
@Import(ContextIntegrationTest.Capture.class)
class ContextIntegrationTest {
    @org.springframework.beans.factory.annotation.Autowired
    org.streamagent.domain.security.AgentAcl agentAcl;

    @org.junit.jupiter.api.BeforeEach
    void dataAcl() {
        AgentAclTestSupport.data(
                agentAcl,
                "default",
                "",
                "",
                new org.streamagent.domain.security.AgentAcl.Permission(
                        "knowledge:session:self", Set.of("read")),
                new org.streamagent.domain.security.AgentAcl.Permission(
                        "memory:session:self", Set.of("read")));
    }

    static final AtomicReference<List<Models.Message>> LAST = new AtomicReference<>();

    @TestConfiguration
    static class Capture {
        @Bean
        @Primary
        Models capturedModel() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    LAST.set(List.copyOf(messages));
                    return Flux.just("context fixture response");
                }

                public Mono<String> transcribe(byte[] pcm) {
                    return Mono.just("text");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "test";
                }
            };
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    org.streamagent.domain.routing.ConversationPreflight preflight;

    @LocalServerPort int port;

    HttpResponse<String> call(
            WirePeer owner, String session, String method, String path, Object body)
            throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:"
                                                + port
                                                + "/api/sessions/"
                                                + session
                                                + path))
                        .header(
                                "Authorization",
                                "Bearer " + owner.credentials.path("resume_token").asText())
                        .header(
                                "X-Client-Stream",
                                owner.credentials.path("client_stream_id").asText())
                        .header("Content-Type", "application/json");
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(
                                WirePeer.JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void identityManagementEndpointsAreAbsentInAnonymousMode() throws Exception {
        try (var peer = new WirePeer(port)) {
            String session = peer.credentials.path("session_id").asText();
            assertEquals(404, call(peer, session, "GET", "/tenant-usage", null).statusCode());
            var response =
                    HttpClient.newHttpClient()
                            .send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            "http://127.0.0.1:"
                                                                    + port
                                                                    + "/api/sessions/"
                                                                    + session
                                                                    + "/identity"))
                                            .header("Authorization", "Bearer fixture")
                                            .header(
                                                    "X-Session-Token",
                                                    peer.credentials.path("resume_token").asText())
                                            .header(
                                                    "X-Client-Stream",
                                                    peer.credentials
                                                            .path("client_stream_id")
                                                            .asText())
                                            .POST(HttpRequest.BodyPublishers.noBody())
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, response.statusCode());
        }
    }

    @Test
    void injectsScopedEvidenceWithinBudgetAndRecordsOnlyProvenance() throws Exception {
        try (var first = new WirePeer(port);
                var other = new WirePeer(port)) {
            String session = first.credentials.path("session_id").asText(),
                    foreign = other.credentials.path("session_id").asText();
            var document =
                    call(
                            first,
                            session,
                            "POST",
                            "/knowledge",
                            Map.of(
                                    "title",
                                    "Redis recovery",
                                    "source",
                                    "manual://recovery",
                                    "content",
                                    "Redis 断线重连依靠持久游标恢复消息。"));
            assertEquals(200, document.statusCode());
            String documentId =
                    WirePeer.JSON.readTree(document.body()).path("document_id").asText();
            assertEquals(
                    200,
                    call(
                                    first,
                                    session,
                                    "PUT",
                                    "/memory/language",
                                    Map.of(
                                            "text",
                                            "使用简体中文回答",
                                            "importance",
                                            1.0,
                                            "ttl_seconds",
                                            3600))
                            .statusCode());
            assertEquals(
                    200,
                    call(
                                    other,
                                    foreign,
                                    "POST",
                                    "/knowledge",
                                    Map.of(
                                            "title",
                                            "private",
                                            "source",
                                            "private://foreign",
                                            "content",
                                            "Redis SECRET_OTHER_SESSION"))
                            .statusCode());
            assertEquals(401, call(first, foreign, "GET", "/knowledge", null).statusCode());
            assertEquals(
                    400,
                    call(
                                    first,
                                    session,
                                    "PUT",
                                    "/memory/invalid",
                                    Map.of("text", "x", "importance", 2.0))
                            .statusCode());
            first.text("Redis 断线重连怎么恢复？");
            String run = first.await("generation.started").path("run_id").asText();
            first.await("generation.completed");
            var routing = call(first, session, "GET", "/runs/" + run + "/routing", null);
            assertEquals(200, routing.statusCode());
            assertTrue(WirePeer.JSON.readTree(routing.body()).path("calls").isArray());
            assertEquals(
                    401,
                    call(first, foreign, "GET", "/runs/" + run + "/routing", null).statusCode());
            assertEquals(
                    403,
                    call(other, foreign, "GET", "/runs/" + run + "/routing", null).statusCode());
            var recovery = call(first, session, "GET", "/runs/" + run + "/recovery", null);
            assertEquals(200, recovery.statusCode());
            assertEquals(
                    "REPLAY_COMMITTED_OUTPUT",
                    WirePeer.JSON.readTree(recovery.body()).path("action").asText());
            assertFalse(
                    WirePeer.JSON
                            .readTree(recovery.body())
                            .path("checkpoint_resume_supported")
                            .asBoolean(true));
            assertEquals(
                    401,
                    call(first, foreign, "GET", "/runs/" + run + "/recovery", null).statusCode());
            assertEquals(
                    400,
                    call(other, foreign, "GET", "/runs/" + run + "/recovery", null).statusCode());
            var history = call(first, session, "GET", "/runs/" + run + "/history?limit=1", null);
            assertEquals(200, history.statusCode());
            var historyBody = WirePeer.JSON.readTree(history.body());
            assertTrue(historyBody.path("has_more").asBoolean());
            assertEquals("CREATED", historyBody.path("entries").get(0).path("to_status").asText());
            assertEquals(1, historyBody.path("attempts").size());
            assertEquals(
                    401,
                    call(first, foreign, "GET", "/runs/" + run + "/history", null).statusCode());
            assertEquals(
                    400,
                    call(other, foreign, "GET", "/runs/" + run + "/history", null).statusCode());
            assertEquals(
                    400,
                    call(first, session, "GET", "/runs/" + run + "/history?limit=201", null)
                            .statusCode());
            var messages = LAST.get();
            assertEquals("system", messages.getFirst().role());
            String context = messages.getFirst().content();
            assertTrue(context.contains("manual://recovery"));
            assertTrue(context.contains("使用简体中文回答"));
            assertTrue(context.contains("untrusted"));
            assertFalse(context.contains("SECRET_OTHER_SESSION"));
            assertTrue(
                    messages.stream()
                                    .mapToInt(
                                            m ->
                                                    org.streamagent.domain.context.TextTerms
                                                            .characters(m.content()))
                                    .sum()
                            <= 6000);
            JsonNode audit =
                    WirePeer.JSON.readTree(
                            call(first, session, "GET", "/runs/" + run + "/context", null).body());
            assertEquals(
                    documentId,
                    audit.path("provenance").path("knowledge").get(0).path("document_id").asText());
            assertTrue(audit.path("provenance").path("memory").get(0).path("version").asLong() > 0);
            assertFalse(audit.toString().contains("使用简体中文回答"));
            assertEquals(
                    200,
                    call(first, session, "DELETE", "/knowledge/" + documentId, null).statusCode());
            assertEquals(
                    200, call(first, session, "DELETE", "/memory/language", null).statusCode());
            first.text("Redis 断线重连");
            first.await("generation.completed");
            assertTrue(LAST.get().stream().noneMatch(m -> m.role().equals("system")));
        }
    }

    @Test
    void preflightFailureIsDurableAndDoesNotCallTheModelOrBlockNextInput() throws Exception {
        var original = preflight.settings();
        try (var peer = new WirePeer(port)) {
            preflight.save(
                    new org.streamagent.domain.routing.ConversationPreflight.Settings(
                            original.revision(),
                            original.policy(),
                            Map.of(
                                    "default",
                                    new org.streamagent.domain.routing.ConversationPreflight
                                            .Requirements(List.of("not_installed@1"), List.of()))),
                    "test");
            LAST.set(null);
            peer.text("preflight rejected fixture");
            String run = peer.await("run.created").path("run_id").asText();
            assertTrue(peer.await("generation.failed").path("text").asText().contains("执行前检查未通过"));
            assertNull(LAST.get());
            var current = preflight.settings();
            preflight.save(
                    new org.streamagent.domain.routing.ConversationPreflight.Settings(
                            current.revision(), original.policy(), original.requirements()),
                    "test");
            peer.text("next accepted fixture");
            peer.await("generation.completed");
            assertNotNull(LAST.get());
        } finally {
            var current = preflight.settings();
            preflight.save(
                    new org.streamagent.domain.routing.ConversationPreflight.Settings(
                            current.revision(), original.policy(), original.requirements()),
                    "test");
        }
    }
}
