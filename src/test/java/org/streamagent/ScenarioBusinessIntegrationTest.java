package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.*;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;

@Tag("business-scenarios")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:scenario-business;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=true",
            "agent.tools.allowed=example_resource_reserve,example_resource_operation_get,example_notification_send,example_notification_operation_get,example_quota_consume,example_quota_operation_get",
            "agent.models.tts-enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.examples.business.enabled=true",
            "agent.worker.drain-ms=0"
        })
@Import(ScenarioBusinessIntegrationTest.Planning.class)
class ScenarioBusinessIntegrationTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    static final ObjectMapper JSON = new ObjectMapper();
    static final ReferenceBusinessFixture BACKEND = backend();

    static ReferenceBusinessFixture backend() {
        try {
            return new ReferenceBusinessFixture();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("agent.examples.business.base-url", () -> BACKEND.base);
        r.add("agent.examples.business.service-token", () -> ReferenceBusinessFixture.TOKEN);
    }

    @TestConfiguration
    static class Planning {
        @Bean
        @Primary
        Models scenarioPlanner() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    var result =
                            messages.stream()
                                    .filter(m -> m.role().equals("tool"))
                                    .reduce((a, b) -> b);
                    if (result.isPresent())
                        return Flux.just(
                                new ChatChunk(
                                        "Scenario result: " + result.get().content(), List.of()));
                    String text =
                            messages.stream()
                                    .filter(m -> m.role().equals("user"))
                                    .reduce((a, b) -> b)
                                    .orElseThrow()
                                    .content();
                    String[] command = text.split(" ", 2);
                    String action = command[0], operation = command[1];
                    String name =
                            switch (action) {
                                case "reserve" -> "example_resource_reserve";
                                case "notify", "forge" -> "example_notification_send";
                                case "consume" -> "example_quota_consume";
                                case "resource-query" -> "example_resource_operation_get";
                                case "notification-query" -> "example_notification_operation_get";
                                case "quota-query" -> "example_quota_operation_get";
                                default -> throw new IllegalArgumentException("fixture action");
                            };
                    var args = JSON.createObjectNode().put("operation_id", operation);
                    if (action.equals("forge"))
                        args.put("message", "tampered")
                                .put("tenant_id", "tenant-b")
                                .put("expected_kind", "quota_consume");
                    return Flux.just(
                            new ChatChunk(
                                    "",
                                    List.of(
                                            new ToolCall(
                                                    "scenario-call",
                                                    "function",
                                                    new FunctionCall(name, args.toString())))));
                }

                public Flux<String> chat(List<Message> messages) {
                    return Flux.just("Scenario answer");
                }

                public Mono<String> transcribe(byte[] pcm) {
                    return Mono.just("fixture");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "fixture";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired AgentConfiguration agents;
    @Autowired ToolLedger ledger;
    @Autowired DurableStore store;

    @BeforeAll
    void definitions() throws Exception {
        for (String name : List.of("resource", "notification", "quota"))
            agents.create(
                    JSON.readValue(
                            Path.of("examples/business-reference/" + name + "-agent.json").toFile(),
                            AgentConfiguration.Configuration.class),
                    "fixture-admin");
    }

    @AfterAll
    void close() {
        BACKEND.close();
    }

    WirePeer peer(String agent, String tenant, String user) throws Exception {
        AgentAclTestSupport.grant(
                agentAcl,
                agent + "-business",
                "",
                tenant,
                agents.get(agent + "-business").allowedTools());
        String scopes =
                "runs:read runs:execute tools:write tool:example_resource_reserve"
                        + " tool:example_resource_operation_get tool:example_notification_send"
                        + " tool:example_notification_operation_get tool:example_quota_consume"
                        + " tool:example_quota_operation_get";
        String jwt =
                SessionSecurityTest.token(
                        tenant,
                        user,
                        scopes,
                        "test-issuer",
                        "test-app",
                        System.currentTimeMillis() + 120000);
        try (var http = HttpClient.newHttpClient()) {
            var response =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:" + port + "/api/sessions"))
                                    .header("Authorization", jwt)
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    JSON.writeValueAsString(
                                                            Map.of(
                                                                    "client_stream_id",
                                                                    UUID.randomUUID().toString(),
                                                                    "agent_id",
                                                                    agent + "-business"))))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            var credentials = (ObjectNode) JSON.readTree(response.body());
            credentials.put("identity_token", jwt);
            return new WirePeer("http://127.0.0.1:" + port, credentials, 0);
        }
    }

    String prepare(String user, String kind, String resource, Map<String, Object> payload)
            throws Exception {
        String id = "scenario-" + UUID.randomUUID();
        var body = new LinkedHashMap<String, Object>(payload);
        body.put("operation_id", id);
        body.put("kind", kind);
        body.put("resource_id", resource);
        var response = BACKEND.prepareScenario("tenant-a", user, body);
        assertEquals(200, response.statusCode(), response.body());
        return id;
    }

    String start(WirePeer peer, String command) throws Exception {
        peer.text(command);
        return peer.await("generation.started").path("run_id").asText();
    }

    Map<String, Object> call(WirePeer peer, String id) {
        return ledger.calls(peer.credentials.path("session_id").asText(), id).getFirst();
    }

    JsonNode receipt(WirePeer peer, String id) throws Exception {
        assertEquals("COMPLETED", call(peer, id).get("status"));
        return JSON.readTree(call(peer, id).get("result_json").toString()).path("value");
    }

    JsonNode execute(WirePeer peer, String command) throws Exception {
        String id = start(peer, command);
        peer.await("generation.completed");
        return receipt(peer, id);
    }

    int remaining() throws Exception {
        for (var account : BACKEND.state().path("quota"))
            if (account.path("resource_id").asText().equals("account-alice"))
                return account.path("remaining").asInt();
        throw new AssertionError("quota account missing");
    }

    @Test
    @Tag("concurrency")
    void competingResourceReservationsProduceOneWinnerAndOneStableRejection() throws Exception {
        String a = prepare("alice", "resource_reserve", "room-a", Map.of()),
                b = prepare("bob", "resource_reserve", "room-a", Map.of());
        try (var first = peer("resource", "tenant-a", "alice");
                var second = peer("resource", "tenant-a", "bob")) {
            first.text("reserve " + a);
            second.text("reserve " + b);
            String ra = first.await("generation.started").path("run_id").asText(),
                    rb = second.await("generation.started").path("run_id").asText();
            first.await("generation.completed");
            second.await("generation.completed");
            var aa = receipt(first, ra);
            var bb = receipt(second, rb);
            assertEquals(
                    Set.of("APPLIED", "REJECTED"),
                    new HashSet<>(
                            List.of(aa.path("outcome").asText(), bb.path("outcome").asText())));
            var denied = aa.path("outcome").asText().equals("REJECTED") ? aa : bb;
            assertEquals("resource_unavailable", denied.path("reason").asText());
            assertEquals(1, BACKEND.state().path("reservations").asInt());
            assertEquals(aa, execute(first, "reserve " + a));
            assertEquals(bb, execute(second, "reserve " + b));
            assertEquals(1, BACKEND.state().path("reservations").asInt());
        }
    }

    @Test
    @Tag("concurrency")
    @Tag("boundary")
    void quotaCannotBecomeNegativeAndExactBalanceCanBeConsumedAfterRestart() throws Exception {
        String a = prepare("alice", "quota_consume", "account-alice", Map.of("units", 3)),
                b = prepare("alice", "quota_consume", "account-alice", Map.of("units", 3));
        try (var first = peer("quota", "tenant-a", "alice");
                var second = peer("quota", "tenant-a", "alice")) {
            first.text("consume " + a);
            second.text("consume " + b);
            String ra = first.await("generation.started").path("run_id").asText(),
                    rb = second.await("generation.started").path("run_id").asText();
            first.await("generation.completed");
            second.await("generation.completed");
            var aa = receipt(first, ra);
            var bb = receipt(second, rb);
            assertEquals(
                    Set.of("APPLIED", "REJECTED"),
                    new HashSet<>(
                            List.of(aa.path("outcome").asText(), bb.path("outcome").asText())));
            assertEquals("COMPLETED", store.run(ra).status());
            assertEquals("COMPLETED", store.run(rb).status());
            assertEquals(2, remaining());
            BACKEND.restart();
            assertEquals(2, remaining());
            assertEquals(aa, execute(first, "consume " + a));
            assertEquals(bb, execute(second, "consume " + b));
            assertEquals(2, remaining());
            String exact = prepare("alice", "quota_consume", "account-alice", Map.of("units", 2));
            assertEquals("APPLIED", execute(first, "consume " + exact).path("outcome").asText());
            assertEquals(0, remaining());
            String empty = prepare("alice", "quota_consume", "account-alice", Map.of("units", 1));
            var rejected = execute(first, "consume " + empty);
            assertEquals("REJECTED", rejected.path("outcome").asText());
            assertEquals("quota_exceeded", rejected.path("reason").asText());
            assertEquals(0, remaining());
        }
    }

    @Test
    @Tag("normal")
    @Tag("idempotency")
    void notificationIsQueuedOnceWithThePreparedRecipientAndMessage() throws Exception {
        String operation =
                prepare(
                        "alice",
                        "notification_send",
                        "contact-alice",
                        Map.of("message", "Meeting starts at 10:00"));
        int before = BACKEND.state().path("notifications").asInt();
        try (var peer = peer("notification", "tenant-a", "alice")) {
            var queued = execute(peer, "notify " + operation);
            assertEquals("QUEUED", queued.path("outcome").asText());
            assertEquals(queued, execute(peer, "notify " + operation));
            assertEquals(before + 1, BACKEND.state().path("notifications").asInt());
            assertTrue(
                    java.util.stream.StreamSupport.stream(
                                    BACKEND.state().path("queued_messages").spliterator(), false)
                            .anyMatch(
                                    message ->
                                            message.path("recipient")
                                                            .asText()
                                                            .equals("contact-alice")
                                                    && message.path("message")
                                                            .asText()
                                                            .equals("Meeting starts at 10:00")));
        }
    }

    @Test
    @Tag("recovery")
    void notificationUncertaintyCanBeReconciledWithoutDuplicateEnqueueOrFalseDeliveryClaims()
            throws Exception {
        for (String fault :
                List.of(
                        "disconnect-after-queue",
                        "wrong-receipt-after-queue",
                        "claimed-delivered")) {
            String operation =
                    prepare(
                            "alice",
                            "notification_send",
                            "contact-alice",
                            Map.of("message", fault));
            int before = BACKEND.state().path("notifications").asInt();
            try (var peer = peer("notification", "tenant-a", "alice")) {
                String original = start(peer, "notify " + operation);
                peer.await("generation.failed");
                assertEquals("UNKNOWN", call(peer, original).get("status"));
                assertEquals(1, call(peer, original).get("attempts"));
                BACKEND.restart();
                var result = execute(peer, "notification-query " + operation);
                assertEquals("QUEUED", result.path("outcome").asText());
                assertEquals(operation, result.path("operation_id").asText());
                assertEquals(result, execute(peer, "notify " + operation));
                assertEquals(before + 1, BACKEND.state().path("notifications").asInt());
                assertEquals("UNKNOWN", call(peer, original).get("status"));
            }
        }
    }

    @Test
    @Tag("authorization")
    void tenantUserAgentAndOperationKindMustAllMatch() throws Exception {
        String operation =
                prepare(
                        "alice",
                        "notification_send",
                        "contact-alice",
                        Map.of("message", "Approved reminder"));
        int before = BACKEND.state().path("notifications").asInt();
        for (var owner : new String[][] {{"tenant-b", "alice"}, {"tenant-a", "bob"}})
            try (var peer = peer("notification", owner[0], owner[1])) {
                String id = start(peer, "notify " + operation);
                peer.await("generation.completed");
                assertEquals("FAILED", call(peer, id).get("status"));
            }
        try (var resource = peer("resource", "tenant-a", "alice")) {
            for (String command : List.of("notify " + operation, "reserve " + operation)) {
                String id = start(resource, command);
                resource.await("generation.completed");
                assertEquals("FAILED", call(resource, id).get("status"));
            }
        }
        assertEquals(before, BACKEND.state().path("notifications").asInt());
    }

    @Test
    @Tag("boundary")
    void malformedPreparationAndPayloadLimitsAreRejectedBeforeEffects() throws Exception {
        var base =
                Map.<String, Object>of(
                        "operation_id",
                        "boundary-operation",
                        "kind",
                        "quota_consume",
                        "resource_id",
                        "account-alice",
                        "units",
                        1);
        for (Object units : List.of(0, -1, 1001, true, 1.5, "1")) {
            var body = new LinkedHashMap<>(base);
            body.put("units", units);
            assertEquals(400, BACKEND.prepareScenario("tenant-a", "alice", body).statusCode());
        }
        for (String operation : List.of("", "x".repeat(65), "../operation")) {
            var body = new LinkedHashMap<>(base);
            body.put("operation_id", operation);
            assertEquals(400, BACKEND.prepareScenario("tenant-a", "alice", body).statusCode());
        }
        var badKind = new LinkedHashMap<>(base);
        badKind.put("kind", List.of("quota_consume"));
        assertEquals(400, BACKEND.prepareScenario("tenant-a", "alice", badKind).statusCode());
        var extra = new LinkedHashMap<>(base);
        extra.put("tenant_id", "tenant-b");
        assertEquals(400, BACKEND.prepareScenario("tenant-a", "alice", extra).statusCode());
        for (String message : List.of("", "x".repeat(1001), "x".repeat(9000)))
            assertEquals(
                    400,
                    BACKEND.prepareScenario(
                                    "tenant-a",
                                    "alice",
                                    Map.of(
                                            "operation_id",
                                            "bad-message",
                                            "kind",
                                            "notification_send",
                                            "resource_id",
                                            "contact-alice",
                                            "message",
                                            message))
                            .statusCode());
        assertEquals(
                200,
                BACKEND.prepareScenario(
                                "tenant-a",
                                "alice",
                                Map.of(
                                        "operation_id",
                                        "x".repeat(64),
                                        "kind",
                                        "notification_send",
                                        "resource_id",
                                        "contact-alice",
                                        "message",
                                        "x".repeat(1000)))
                        .statusCode());
        String upper = prepare("bob", "quota_consume", "account-bob", Map.of("units", 1000));
        try (var peer = peer("quota", "tenant-a", "bob")) {
            assertEquals(
                    "quota_exceeded",
                    execute(peer, "consume " + upper).path("reason").asText(),
                    "valid upper-bound input can still be refused by business policy");
        }
    }

    @Test
    @Tag("boundary")
    @Tag("authorization")
    void modelCannotChangePayloadAndPreparationConflictsCannotRedefineIntent() throws Exception {
        String operation =
                prepare(
                        "alice",
                        "notification_send",
                        "contact-alice",
                        Map.of("message", "Frozen reminder"));
        int before = BACKEND.state().path("notifications").asInt();
        assertEquals(
                409,
                BACKEND.prepareScenario(
                                "tenant-a",
                                "alice",
                                Map.of(
                                        "operation_id",
                                        operation,
                                        "kind",
                                        "notification_send",
                                        "resource_id",
                                        "contact-alice",
                                        "message",
                                        "Different message"))
                        .statusCode());
        try (var peer = peer("notification", "tenant-a", "alice")) {
            for (String command :
                    List.of(
                            "forge " + operation,
                            "notify " + "x".repeat(65),
                            "notify unknown-operation")) {
                String id = start(peer, command);
                peer.await("generation.completed");
                assertEquals("FAILED", call(peer, id).get("status"));
            }
            assertEquals(
                    "PREPARED",
                    execute(peer, "notification-query " + operation).path("outcome").asText());
        }
        assertEquals(before, BACKEND.state().path("notifications").asInt());
    }
}
