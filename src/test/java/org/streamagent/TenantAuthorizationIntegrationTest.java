package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.ToolEngine;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.*;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:tenant-authorization;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.admin.key=fixture-admin-key",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.tools.enabled=true",
            "agent.tools.allowed=math_calculate,memory_put",
            "agent.tools.allow-writes=true"
        })
@Import(TenantAuthorizationIntegrationTest.Planning.class)
class TenantAuthorizationIntegrationTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    static final List<List<Models.Message>> PROMPTS = new CopyOnWriteArrayList<>();
    static final List<List<Models.ToolSpec>> CATALOGS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Planning {
        @Bean
        @Primary
        Models planner() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    CATALOGS.add(tools);
                    return chat(messages).map(text -> new ChatChunk(text, List.of()));
                }

                public Flux<String> chat(List<Message> messages) {
                    PROMPTS.add(messages);
                    return Flux.just("tenant response");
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

    @LocalServerPort int port;
    @Autowired ToolRegistry registry;
    @Autowired ToolEngine engine;
    @Autowired DurableStore store;
    @Autowired SessionSecurity security;
    final Map<String, String> callerTokens = new ConcurrentHashMap<>();
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> request(
            String method, String path, String authorization, String stream, String body)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json");
        if (authorization != null) {
            request.header("Authorization", authorization);
            String caller = callerTokens.get(authorization);
            if (caller != null) request.header("X-Identity-Token", caller);
        }
        if (stream != null) request.header("X-Client-Stream", stream);
        return http.send(
                request.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    JsonNode create(String tenant, String user, String scopes) throws Exception {
        AgentAclTestSupport.grant(
                agentAcl, "default", "", tenant, List.of("math_calculate", "memory_put"));
        AgentAclTestSupport.data(
                agentAcl,
                "default",
                "",
                tenant,
                new org.streamagent.domain.security.AgentAcl.Permission(
                        "knowledge:session:self", Set.of("read")),
                new org.streamagent.domain.security.AgentAcl.Permission(
                        "memory:session:self", Set.of("read", "write")));
        String token =
                SessionSecurityTest.token(
                        tenant,
                        user,
                        scopes,
                        "test-issuer",
                        "test-app",
                        System.currentTimeMillis() + 60000);
        var response =
                request(
                        "POST",
                        "/api/sessions",
                        token,
                        null,
                        "{\"client_stream_id\":\"" + UUID.randomUUID() + "\"}");
        assertEquals(200, response.statusCode(), response.body());
        var credentials =
                (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(response.body());
        credentials.put("identity_token", token);
        callerTokens.put("Bearer " + credentials.path("resume_token").asText(), token);
        return credentials;
    }

    @Test
    void identityRefreshRequiresSameOwnerAndRejectsRevokedCredentials() throws Exception {
        var a = create("refresh-tenant", "alice", "runs:read runs:execute");
        String session = a.path("session_id").asText(),
                stream = a.path("client_stream_id").asText(),
                token = a.path("resume_token").asText();
        var binding = store.attach(session, token, stream, 0);
        for (String user : List.of("bob", "alice")) {
            String jwt =
                    SessionSecurityTest.token(
                            "refresh-tenant",
                            user,
                            "runs:read",
                            "test-issuer",
                            "test-app",
                            System.currentTimeMillis() + 60000);
            var req =
                    HttpRequest.newBuilder(
                                    URI.create(
                                            "http://127.0.0.1:"
                                                    + port
                                                    + "/api/sessions/"
                                                    + session
                                                    + "/identity"))
                            .header("Authorization", jwt)
                            .header("X-Session-Token", token)
                            .header("X-Client-Stream", stream)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build();
            assertEquals(
                    user.equals("alice") ? 200 : 401,
                    http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertFalse(store.owns(binding));
        assertThrows(
                DurableStore.ProtocolException.class,
                () -> security.require(session, "runs:execute"));
        store.revoke(session);
        assertThrows(
                DurableStore.ProtocolException.class,
                () ->
                        store.refreshIdentity(
                                session,
                                token,
                                stream,
                                security.verify(
                                        SessionSecurityTest.token(
                                                "refresh-tenant",
                                                "alice",
                                                "runs:read",
                                                "test-issuer",
                                                "test-app",
                                                System.currentTimeMillis() + 60000))));
    }

    @Test
    void scopesPruneCatalogBindContextAndIsolateTenantResources() throws Exception {
        assertEquals(
                401,
                request("POST", "/api/sessions", null, null, "{\"client_stream_id\":\"anonymous\"}")
                        .statusCode());
        var a =
                create(
                        "tenant-a",
                        "alice",
                        "runs:execute runs:read tool:math_calculate knowledge:write"
                                + " knowledge:read");
        var b = create("tenant-b", "bob", "runs:execute runs:read");
        String sa = a.path("session_id").asText(), sb = b.path("session_id").asText();
        String authA = "Bearer " + a.path("resume_token").asText(),
                authB = "Bearer " + b.path("resume_token").asText(),
                streamA = a.path("client_stream_id").asText(),
                streamB = b.path("client_stream_id").asText();
        assertEquals(Set.of("math_calculate"), registry.snapshot(sa).keySet());
        assertTrue(registry.snapshot(sb).isEmpty());
        String doc =
                json.readTree(
                                request(
                                                "POST",
                                                "/api/sessions/" + sa + "/knowledge",
                                                authA,
                                                streamA,
                                                "{\"title\":\"private\",\"content\":\"TENANT_A_SECRET"
                                                    + " redis\"}")
                                        .body())
                        .path("document_id")
                        .asText();
        assertFalse(doc.isEmpty());
        assertEquals(
                401,
                request("GET", "/api/sessions/" + sa + "/knowledge", authB, streamB, null)
                        .statusCode());
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/sessions/" + sb + "/knowledge",
                                authB,
                                streamB,
                                "{\"title\":\"x\",\"content\":\"x\"}")
                        .statusCode());
        assertEquals(
                403,
                request("DELETE", "/api/sessions/" + sb + "/knowledge/" + doc, authB, streamB, null)
                        .statusCode());
        assertEquals(
                403,
                request("DELETE", "/api/sessions/" + sb + "/memory/key", authB, streamB, null)
                        .statusCode());
        PROMPTS.clear();
        CATALOGS.clear();
        try (var peer = new WirePeer("http://127.0.0.1:" + port, a, 0)) {
            peer.text("redis");
            peer.await("generation.completed");
        }
        assertEquals("math_calculate", CATALOGS.getFirst().getFirst().function().name());
        String prompt = store.json(PROMPTS.getLast());
        assertTrue(prompt.contains("tenant-a"));
        assertTrue(prompt.contains("alice"));
        assertFalse(prompt.contains("must-not-enter-context"));
        try (var peer = new WirePeer("http://127.0.0.1:" + port, b, 0)) {
            peer.text("redis");
            peer.await("generation.completed");
        }
        String other = store.json(PROMPTS.getLast());
        assertTrue(other.contains("tenant-b"));
        assertFalse(other.contains("TENANT_A_SECRET"));
        assertFalse(other.contains("tenant-a"));
        // Even a stale, unfiltered catalog cannot authorize execution.
        var binding = store.attach(sb, b.path("resume_token").asText(), streamB, 0);
        var run =
                store.claim(
                        store.accept(binding, DurableStoreTest.command(2, "execute directly"))
                                .runId(),
                        "security-test",
                        10000);
        var call =
                new Models.ToolCall(
                        "denied_call",
                        "function",
                        new Models.FunctionCall("math_calculate", "{\"expression\":\"1+1\"}"));
        String denied =
                engine.execute(
                        run,
                        call,
                        1,
                        registry.snapshot(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                        "");
        assertTrue(denied.contains("\"ok\":false"));
        assertFalse(denied.contains("\"value\":2"));
        store.fail(run, "done");
        var noExecute = create("tenant-a", "reader", "runs:read");
        var readBinding =
                store.attach(
                        noExecute.path("session_id").asText(),
                        noExecute.path("resume_token").asText(),
                        noExecute.path("client_stream_id").asText(),
                        0);
        assertThrows(
                DurableStore.ProtocolException.class,
                () -> store.accept(readBinding, DurableStoreTest.command(1, "forbidden")));
        try (var readOnlyPeer = new WirePeer("http://127.0.0.1:" + port, noExecute, 0)) {
            var command = readOnlyPeer.text("forbidden");
            var rejection = readOnlyPeer.await("command.nack");
            assertEquals("unauthorized", rejection.path("text").asText());
            assertEquals(command.get("command_id"), rejection.path("command_id").asText());
            assertEquals(1, rejection.path("expected_client_seq").asLong());
            assertTrue(rejection.path("state").path("not_accepted").asBoolean());
        }
        assertEquals(
                200, request("DELETE", "/api/sessions/" + sb, authB, streamB, null).statusCode());
        assertFalse(store.owns(binding));
        assertThrows(
                DurableStore.ProtocolException.class,
                () -> store.attach(sb, b.path("resume_token").asText(), streamB, 0));
        assertEquals(401, request("GET", "/api/sessions/" + sb, authB, streamB, null).statusCode());
    }
}
