package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.conversation.Conversations;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.conversations-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.models.mode=fake",
            "agent.login.enabled=false",
            "spring.datasource.url=jdbc:h2:mem:conversation-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=true",
            "agent.tools.allowed=user_memory_search,user_memory_put"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApplicationConversationsHttpTest {
    @LocalServerPort int port;
    @Autowired Conversations conversations;
    @Autowired AgentConfiguration agents;
    @Autowired ApiAccess access;
    @Autowired ApplicationTenants tenants;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    @Test
    void fullApplicationStartsAndServesConversationTurnsSseAndOwnership() throws Exception {
        var json = new ObjectMapper();
        agents.create(
                new AgentConfiguration.Configuration(
                        "chat-http",
                        0,
                        "Chat",
                        "Talk naturally.",
                        true,
                        16000,
                        8,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        4,
                        0,
                        0),
                "test");
        conversations.publish(
                new Conversations.Publication(
                        "chat-http", "1", "chat-http", null, null, null, null, 3600),
                agents.get("chat-http").revision(),
                "test");
        access.save(
                new ApiAccess.Client(
                        "conversation-http",
                        "HTTP conversation",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test");
        var defaults = ApplicationTenants.defaults("conversation-http");
        tenants.save(
                new ApplicationTenants.Policy(
                        "conversation-http",
                        true,
                        true,
                        0,
                        defaults.tenant(),
                        defaults.subject(),
                        100,
                        100),
                "test");
        conversations.grant("conversation-http", "chat-http", "1", true, "test");
        var issued =
                access.issue(
                        "conversation-http",
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 60000),
                        "test");
        try (var http = HttpClient.newHttpClient()) {
            var create =
                    send(
                            http,
                            issued.apiKey(),
                            "POST",
                            "/api/v1/conversations",
                            "user",
                            "create",
                            Map.of("capability_id", "chat-http", "capability_version", "1"));
            assertEquals(201, create.statusCode(), create.body());
            String id = json.readTree(create.body()).path("id").asText();
            assertFalse(create.body().contains("resume_token"));
            var submit =
                    send(
                            http,
                            issued.apiKey(),
                            "POST",
                            "/api/v1/conversations/" + id + "/turns",
                            "user",
                            "turn",
                            Map.of("text", "hello"));
            assertEquals(200, submit.statusCode(), submit.body());
            String turn = json.readTree(submit.body()).path("turn_id").asText();
            assertFalse(turn.isBlank());
            var duplicate =
                    send(
                            http,
                            issued.apiKey(),
                            "POST",
                            "/api/v1/conversations/" + id + "/turns",
                            "user",
                            "turn",
                            Map.of("text", "hello"));
            assertEquals(turn, json.readTree(duplicate.body()).path("turn_id").asText());
            var complete =
                    org.springframework.web.reactive.function.client.WebClient.create(
                                    "http://127.0.0.1:" + port)
                            .get()
                            .uri("/api/v1/conversations/" + id + "/events")
                            .header("X-API-Key", issued.apiKey())
                            .header("X-Agent-Tenant", "tenant")
                            .header("X-Agent-Subject", "user")
                            .retrieve()
                            .bodyToFlux(
                                    new org.springframework.core.ParameterizedTypeReference<
                                            org.springframework.http.codec.ServerSentEvent<
                                                    JsonNode>>() {})
                            .filter(e -> "generation.completed".equals(e.event()))
                            .next()
                            .block(Duration.ofSeconds(10));
            assertNotNull(complete);
            assertTrue(complete.id().startsWith(id + ":"));
            var result =
                    send(
                            http,
                            issued.apiKey(),
                            "GET",
                            "/api/v1/conversations/" + id + "/turns/" + turn,
                            "user",
                            null,
                            null);
            assertEquals(200, result.statusCode(), result.body());
            assertEquals("COMPLETED", json.readTree(result.body()).path("status").asText());
            var denied =
                    send(
                            http,
                            issued.apiKey(),
                            "GET",
                            "/api/v1/conversations/" + id,
                            "other",
                            null,
                            null);
            assertEquals(404, denied.statusCode(), denied.body());
            assertEquals(
                    400,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "POST",
                                    "/api/v1/conversations/" + id + "/turns",
                                    "user",
                                    "unknown",
                                    Map.of("text", "hello", "model_url", "https://invalid.example"))
                            .statusCode());
            assertEquals(
                    200,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "POST",
                                    "/api/v1/conversations/" + id + "/close",
                                    "user",
                                    null,
                                    null)
                            .statusCode());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=(SELECT session_id"
                                    + " FROM agent_conversation WHERE conversation_id=?)",
                            Integer.class,
                            id));
        }
    }

    @Autowired org.streamagent.domain.conversation.ConversationReminders reminders;

    @Test
    void extensionHttpRoutesEnforceUserMemoryVersionsAndReminderAck() throws Exception {
        var json = new ObjectMapper();
        String client = "extension-http";
        agents.create(
                new AgentConfiguration.Configuration(
                        "extensions-http",
                        0,
                        "Extensions",
                        "Remember explicit facts.",
                        true,
                        16000,
                        8,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of("user_memory_search", "user_memory_put"),
                        4,
                        0,
                        0),
                "test");
        conversations.publish(
                new Conversations.Publication(
                        "extensions-http",
                        "1",
                        "extensions-http",
                        null,
                        null,
                        null,
                        null,
                        3600,
                        new Conversations.Features(true, true, Set.of())),
                agents.get("extensions-http").revision(),
                "test");
        access.save(
                new ApiAccess.Client(
                        client,
                        "Extensions",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test");
        var policy = ApplicationTenants.defaults(client);
        tenants.save(
                new ApplicationTenants.Policy(
                        client, true, true, 0, policy.tenant(), policy.subject(), 100, 100),
                "test");
        conversations.grant(client, "extensions-http", "1", true, "test");
        var issued =
                access.issue(
                        client,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 60000),
                        "test");
        try (var http = HttpClient.newHttpClient()) {
            var created =
                    send(
                            http,
                            issued.apiKey(),
                            "POST",
                            "/api/v1/conversations",
                            "user",
                            "create",
                            Map.of("capability_id", "extensions-http", "capability_version", "1"));
            assertEquals(201, created.statusCode(), created.body());
            String root =
                    "/api/v1/conversations/" + json.readTree(created.body()).path("id").asText();
            var write =
                    send(
                            http,
                            issued.apiKey(),
                            "PUT",
                            root + "/user-memory/drink",
                            "user",
                            null,
                            Map.of("text", "tea", "expected_version", 0, "ttl_seconds", 3600));
            assertEquals(200, write.statusCode(), write.body());
            assertEquals(
                    409,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "PUT",
                                    root + "/user-memory/drink",
                                    "user",
                                    null,
                                    Map.of("text", "coffee", "expected_version", 0))
                            .statusCode());
            assertEquals(
                    400,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "PUT",
                                    root + "/user-memory/drink",
                                    "user",
                                    null,
                                    Map.of("text", "coffee", "expected_version", 1.5))
                            .statusCode());
            assertEquals(
                    400,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "PUT",
                                    root + "/user-memory/drink",
                                    "user",
                                    null,
                                    Map.of("text", "coffee"))
                            .statusCode());
            assertEquals(
                    "tea",
                    json.readTree(
                                    send(
                                                    http,
                                                    issued.apiKey(),
                                                    "GET",
                                                    root + "/user-memory/drink",
                                                    "user",
                                                    null,
                                                    null)
                                            .body())
                            .path("text")
                            .asText());
            assertEquals(
                    404,
                    send(http, issued.apiKey(), "GET", root + "/user-memory", "other", null, null)
                            .statusCode());
            assertEquals(
                    200,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "DELETE",
                                    root + "/user-memory/drink?expected_version=1",
                                    "user",
                                    null,
                                    null)
                            .statusCode());
            assertTrue(
                    json.readTree(
                                    send(
                                                    http,
                                                    issued.apiKey(),
                                                    "GET",
                                                    root + "/user-memory/drink",
                                                    "user",
                                                    null,
                                                    null)
                                            .body())
                            .path("deleted")
                            .asBoolean());
            long due = System.currentTimeMillis() + 60000;
            var scheduled =
                    send(
                            http,
                            issued.apiKey(),
                            "POST",
                            root + "/reminders",
                            "user",
                            "schedule",
                            Map.of(
                                    "text",
                                    "drink",
                                    "recipient_ref",
                                    "device:one",
                                    "due_at",
                                    due,
                                    "expires_at",
                                    due + 60000));
            assertEquals(200, scheduled.statusCode(), scheduled.body());
            String reminder = json.readTree(scheduled.body()).path("reminder_id").asText();
            db.update(
                    "UPDATE agent_conversation_reminder SET due_at=? WHERE reminder_id=?",
                    System.currentTimeMillis() - 1,
                    reminder);
            reminders.sweep();
            var deliveries =
                    json.readTree(
                                    send(
                                                    http,
                                                    issued.apiKey(),
                                                    "GET",
                                                    root + "/deliveries",
                                                    "user",
                                                    null,
                                                    null)
                                            .body())
                            .path("items");
            assertEquals(1, deliveries.size());
            String delivery = deliveries.get(0).path("delivery_id").asText();
            assertEquals(
                    200,
                    send(
                                    http,
                                    issued.apiKey(),
                                    "POST",
                                    root + "/deliveries/" + delivery + "/ack",
                                    "user",
                                    null,
                                    null)
                            .statusCode());
            assertEquals(
                    0,
                    json.readTree(
                                    send(
                                                    http,
                                                    issued.apiKey(),
                                                    "GET",
                                                    root + "/deliveries",
                                                    "user",
                                                    null,
                                                    null)
                                            .body())
                            .path("items")
                            .size());
        }
    }

    @Test
    void persistedInputSubmissionIsScopedAndIdempotentOverHttp() throws Exception {
        var json = new ObjectMapper();
        String client = "input-http";
        agents.create(
                new AgentConfiguration.Configuration(
                        "input-http",
                        0,
                        "Input retry",
                        "Answer.",
                        true,
                        16000,
                        8,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        4,
                        0,
                        0),
                "test");
        conversations.publish(
                new Conversations.Publication(
                        "input-http", "1", "input-http", null, null, null, null, 3600),
                agents.get("input-http").revision(),
                "test");
        access.save(
                new ApiAccess.Client(
                        client,
                        "Input",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test");
        var policy = ApplicationTenants.defaults(client);
        tenants.save(
                new ApplicationTenants.Policy(
                        client, true, true, 0, policy.tenant(), policy.subject(), 100, 100),
                "test");
        conversations.grant(client, "input-http", "1", true, "test");
        var issued =
                access.issue(
                        client,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 60000),
                        "test");
        var caller = access.authenticate(issued.apiKey(), "conversations:create", "tenant", "user");
        String id = (String) conversations.create(caller, "create", "input-http", "1").get("id");
        String input = UUID.randomUUID().toString();
        // Simulate a finalized input left by a previous gateway process, independent of its old
        // connection lease.
        db.update(
                "INSERT INTO"
                    + " agent_conversation_input(input_id,conversation_id,client_id,business_tenant,business_subject,idempotency_hash,connection_epoch,status,audio_bytes,final_idempotency_hash,transcript,started_at,deadline,finished_at)"
                    + " VALUES(?,?,?,?,?,?,1,'FINALIZED',32,?,?,?,0,?)",
                input,
                id,
                client,
                "tenant",
                "user",
                ApiAccess.hash(access.scopeKey(caller, "start")),
                ApiAccess.hash(access.scopeKey(caller, "end")),
                "Remember tea",
                System.currentTimeMillis() - 1000,
                System.currentTimeMillis());
        try (var http = HttpClient.newHttpClient()) {
            String path = "/api/v1/conversations/" + id + "/inputs/" + input + "/submit";
            assertEquals(
                    404,
                    send(http, issued.apiKey(), "POST", path, "other", "end", null).statusCode());
            assertEquals(
                    409,
                    send(http, issued.apiKey(), "POST", path, "user", "wrong-key", null)
                            .statusCode());
            var first = send(http, issued.apiKey(), "POST", path, "user", "end", null);
            assertEquals(200, first.statusCode(), first.body());
            String turn = json.readTree(first.body()).path("turn_id").asText();
            assertFalse(turn.isBlank());
            var replay = send(http, issued.apiKey(), "POST", path, "user", "end", null);
            assertEquals(200, replay.statusCode(), replay.body());
            assertEquals(turn, json.readTree(replay.body()).path("turn_id").asText());
            assertTrue(json.readTree(replay.body()).path("replayed").asBoolean());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=(SELECT session_id"
                                    + " FROM agent_conversation WHERE conversation_id=?)",
                            Integer.class,
                            id));
        }
    }

    private HttpResponse<String> send(
            HttpClient client,
            String key,
            String method,
            String path,
            String subject,
            String idem,
            Object body)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-API-Key", key)
                        .header("X-Agent-Tenant", "tenant")
                        .header("X-Agent-Subject", subject);
        if (idem != null) request.header("Idempotency-Key", idem);
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(
                request.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(
                                                new ObjectMapper().writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
