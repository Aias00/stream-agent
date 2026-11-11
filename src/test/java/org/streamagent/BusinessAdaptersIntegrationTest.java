package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.ToolLedger;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:business-adapters;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=true",
            "agent.tools.allowed=example_faq_search,example_ticket_get,example_ticket_add_note,example_ticket_operation_get",
            "agent.tools.max-calls=3",
            "agent.models.tts-enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.examples.business.enabled=true",
            "agent.worker.drain-ms=0"
        })
@Import(BusinessAdaptersIntegrationTest.Planning.class)
@Tag("business-reference")
class BusinessAdaptersIntegrationTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    static final ObjectMapper JSON = new ObjectMapper();
    static final ReferenceBusinessFixture BACKEND = startBackend();

    static ReferenceBusinessFixture startBackend() {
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

    static final class PendingPlan {
        final Sinks.One<Models.ChatChunk> result = Sinks.one();
        final CountDownLatch started = new CountDownLatch(1), cancelled = new CountDownLatch(1);
    }

    static volatile PendingPlan pending;

    @TestConfiguration
    static class Planning {
        @Bean
        @Primary
        Models businessPlanner() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    var result =
                            messages.stream()
                                    .filter(m -> m.role().equals("tool"))
                                    .reduce((a, b) -> b);
                    if (result.isPresent())
                        return Flux.just(
                                new ChatChunk(
                                        "Business result: " + result.get().content(), List.of()));
                    String query =
                            messages.stream()
                                    .filter(m -> m.role().equals("user"))
                                    .reduce((a, b) -> b)
                                    .orElseThrow()
                                    .content();
                    if (query.equals("wait-before-write")) {
                        var plan = pending;
                        return plan.result
                                .asMono()
                                .flux()
                                .doOnSubscribe(ignored -> plan.started.countDown())
                                .doOnCancel(plan.cancelled::countDown);
                    }
                    String[] command = query.split(" ", 2);
                    String action = command[0],
                            operation = command.length == 2 ? command[1] : "unprepared-operation";
                    String name;
                    String args;
                    switch (action) {
                        case "faq", "invalid-faq-result" -> {
                            name = "example_faq_search";
                            args =
                                    "{\"query\":\""
                                            + (action.equals("faq") ? "help" : "invalid-result")
                                            + "\"}";
                        }
                        case "ticket" -> {
                            name = "example_ticket_get";
                            args = "{\"ticket_id\":\"ticket-a\"}";
                        }
                        case "operation" -> {
                            name = "example_ticket_operation_get";
                            args = "{\"operation_id\":\"" + operation + "\"}";
                        }
                        case "forge-identity" -> {
                            name = "example_ticket_add_note";
                            args =
                                    "{\"operation_id\":\""
                                            + operation
                                            + "\",\"tenant_id\":\"tenant-a\"}";
                        }
                        case "forge-payload" -> {
                            name = "example_ticket_add_note";
                            args = "{\"operation_id\":\"" + operation + "\",\"note\":\"forged\"}";
                        }
                        default -> {
                            name = "example_ticket_add_note";
                            args = "{\"operation_id\":\"" + operation + "\"}";
                        }
                    }
                    return Flux.just(
                            new ChatChunk(
                                    "",
                                    List.of(
                                            new ToolCall(
                                                    "business_call",
                                                    "function",
                                                    new FunctionCall(name, args)))));
                }

                public Flux<String> chat(List<Message> messages) {
                    return Flux.just("Business answer");
                }

                public Mono<String> transcribe(byte[] pcm) {
                    return Mono.just("faq");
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
    @Autowired JdbcTemplate db;
    @Autowired org.streamagent.infrastructure.persistence.DurableStore store;

    @BeforeAll
    void definitions() throws Exception {
        for (String name : List.of("faq", "ticket"))
            agents.create(
                    JSON.readValue(
                            Path.of("examples/business-reference/" + name + "-agent.json").toFile(),
                            AgentConfiguration.Configuration.class),
                    "fixture-admin");
    }

    @AfterAll
    void stopBackend() {
        BACKEND.close();
    }

    WirePeer peer(String agent, String tenant, String user, boolean write) throws Exception {
        AgentAclTestSupport.grant(agentAcl, agent, "", tenant, agents.get(agent).allowedTools());
        String scopes =
                "runs:read runs:execute runs:cancel tool:example_faq_search tool:example_ticket_get"
                        + " tool:example_ticket_add_note tool:example_ticket_operation_get"
                        + (write ? " tools:write" : "");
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
                                                                    agent))))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            var credentials = (ObjectNode) JSON.readTree(response.body());
            credentials.put("identity_token", jwt);
            return new WirePeer("http://127.0.0.1:" + port, credentials, 0);
        }
    }

    String run(WirePeer peer, String text) throws Exception {
        peer.text(text);
        return peer.await("generation.started").path("run_id").asText();
    }

    Map<String, Object> call(WirePeer peer, String run) {
        return ledger.calls(peer.credentials.path("session_id").asText(), run).getFirst();
    }

    String prepare(String note) throws Exception {
        String operation = "op-" + UUID.randomUUID();
        assertEquals(
                200,
                BACKEND.prepare("tenant-a", "alice", operation, "ticket-a", note).statusCode());
        return operation;
    }

    JsonNode receipt(WirePeer peer, String run) throws Exception {
        return JSON.readTree(call(peer, run).get("result_json").toString()).path("value");
    }

    @Test
    @Tag("normal")
    void twoDifferentBusinessesRunThroughTheSameAuthenticatedSessionAndWorkerKernel()
            throws Exception {
        try (var faq = peer("faq-business", "tenant-b", "alice", false);
                var ticket = peer("ticket-business", "tenant-a", "alice", true)) {
            String a = run(faq, "faq");
            faq.await("generation.completed");
            assertEquals("COMPLETED", call(faq, a).get("status"));
            assertTrue(call(faq, a).get("result_json").toString().contains("tenant-b/faq"));
            String b = run(ticket, "ticket");
            ticket.await("generation.completed");
            assertEquals("COMPLETED", call(ticket, b).get("status"));
            assertTrue(call(ticket, b).get("result_json").toString().contains("Delivery enquiry"));
            assertFalse(faq.durable.toString().contains(ReferenceBusinessFixture.TOKEN));
            assertTrue(ledger.calls(faq.credentials.path("session_id").asText(), b).isEmpty());
        }
    }

    @Test
    @Tag("authorization")
    void agentPolicyAndCallerWritePermissionRejectBeforeAnyExternalWrite() throws Exception {
        for (var scenario :
                List.of(Map.entry("faq-business", true), Map.entry("ticket-business", false))) {
            String operation = prepare("Permission check");
            int before = BACKEND.state().path("requests").size();
            try (var peer = peer(scenario.getKey(), "tenant-a", "alice", scenario.getValue())) {
                String id = run(peer, "add-note " + operation);
                peer.await("generation.completed");
                assertEquals("FAILED", call(peer, id).get("status"));
                assertEquals(before, BACKEND.state().path("requests").size());
            }
        }
    }

    @Test
    @Tag("authorization")
    void upstreamChecksTenantAndUserAclEvenWhenFrameworkToolScopesAllowTheTool() throws Exception {
        for (var identity : new String[][] {{"tenant-b", "alice"}, {"tenant-a", "bob"}})
            try (var peer = peer("ticket-business", identity[0], identity[1], true)) {
                String id = run(peer, "ticket");
                peer.await("generation.completed");
                var c = call(peer, id);
                assertEquals("FAILED", c.get("status"));
                assertEquals("business_request_rejected", c.get("error_code"));
            }
    }

    @Test
    @Tag("authorization")
    @Tag("boundary")
    void rejectsModelSuppliedIdentityAndInvalidBusinessResult() throws Exception {
        String operation = prepare("Immutable note");
        int before = BACKEND.state().path("requests").size();
        for (String query : List.of("forge-identity", "forge-payload"))
            try (var peer = peer("ticket-business", "tenant-a", "alice", true)) {
                String id = run(peer, query + " " + operation);
                peer.await("generation.completed");
                assertEquals("FAILED", call(peer, id).get("status"));
                assertEquals(before, BACKEND.state().path("requests").size());
            }
        try (var peer = peer("faq-business", "tenant-a", "alice", false)) {
            String id = run(peer, "invalid-faq-result");
            peer.await("generation.completed");
            var c = call(peer, id);
            assertEquals("FAILED", c.get("status"));
            assertFalse(c.get("result_json").toString().contains("42"));
        }
    }

    @Test
    @Tag("idempotency")
    void duplicateClientCommandDoesNotDuplicateTheExternalBusinessWrite() throws Exception {
        String operation = prepare("Please investigate");
        int before = BACKEND.state().path("notes").asInt();
        try (var peer = peer("ticket-business", "tenant-a", "alice", true)) {
            var command = peer.text("add-note " + operation);
            String id = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            assertEquals("COMPLETED", call(peer, id).get("status"));
            assertEquals(before + 1, BACKEND.state().path("notes").asInt());
            peer.acks.clear();
            peer.raw(command);
            assertNotNull(peer.acks.poll(3, TimeUnit.SECONDS));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                            Integer.class,
                            peer.credentials.path("session_id").asText()));
            assertEquals(1, ledger.calls(peer.credentials.path("session_id").asText(), id).size());
            assertEquals(before + 1, BACKEND.state().path("notes").asInt());
        }
    }

    @Test
    @Tag("recovery")
    @Tag("idempotency")
    void uncertainWriteCanBeReconciledAcrossRunsAndBackendRestartWithoutRepeatingTheEffect()
            throws Exception {
        for (String fault : List.of("disconnect-after-write", "wrong-receipt-after-write")) {
            String operation = prepare(fault);
            int before = BACKEND.state().path("notes").asInt();
            try (var peer = peer("ticket-business", "tenant-a", "alice", true)) {
                String id = run(peer, "add-note " + operation);
                peer.await("generation.failed");
                var c = call(peer, id);
                assertEquals("UNKNOWN", c.get("status"));
                assertEquals(1, c.get("attempts"));
                assertEquals(before + 1, BACKEND.state().path("notes").asInt());
                BACKEND.restart();
                String query = run(peer, "operation " + operation);
                peer.await("generation.completed");
                var confirmed = receipt(peer, query);
                assertEquals("APPLIED", confirmed.path("outcome").asText());
                assertEquals(operation, confirmed.path("operation_id").asText());
                assertEquals(
                        "UNKNOWN",
                        call(peer, id).get("status"),
                        "later business confirmation must not rewrite the original tool"
                                + " observation");
                int writesBefore =
                        (int)
                                java.util.stream.StreamSupport.stream(
                                                BACKEND.state().path("requests").spliterator(),
                                                false)
                                        .filter(
                                                request ->
                                                        request.path("path")
                                                                .asText()
                                                                .equals("/tickets/add-note"))
                                        .count();
                String retried = run(peer, "add-note " + operation);
                peer.await("generation.completed");
                assertEquals(confirmed, receipt(peer, retried));
                assertNotEquals(c.get("call_id"), call(peer, retried).get("call_id"));
                assertEquals(
                        writesBefore,
                        java.util.stream.StreamSupport.stream(
                                        BACKEND.state().path("requests").spliterator(), false)
                                .filter(
                                        request ->
                                                request.path("path")
                                                        .asText()
                                                        .equals("/tickets/add-note"))
                                .count(),
                        "an already confirmed operation must not be posted again");
                assertEquals(before + 1, BACKEND.state().path("notes").asInt());
            }
        }
    }

    @Test
    @Tag("contract")
    void completedRunDoesNotTurnPreparedOrRejectedOperationIntoBusinessSuccess() throws Exception {
        String operation = prepare("Not applied yet");
        int before = BACKEND.state().path("notes").asInt();
        try (var peer = peer("ticket-business", "tenant-a", "alice", true)) {
            String query = run(peer, "operation " + operation);
            peer.await("generation.completed");
            assertEquals("COMPLETED", store.run(query).status());
            assertEquals("PREPARED", receipt(peer, query).path("outcome").asText());
            String rejected = run(peer, "add-note unregistered-operation");
            peer.await("generation.completed");
            assertEquals("COMPLETED", store.run(rejected).status());
            assertEquals("FAILED", call(peer, rejected).get("status"));
            assertEquals(before, BACKEND.state().path("notes").asInt());
        }
        for (var identity : new String[][] {{"tenant-b", "alice"}, {"tenant-a", "bob"}})
            try (var peer = peer("ticket-business", identity[0], identity[1], true)) {
                String query = run(peer, "operation " + operation);
                peer.await("generation.completed");
                assertEquals("FAILED", call(peer, query).get("status"));
            }
    }

    @Test
    @Tag("cancellation")
    void cancelledAndRevokedRunsCannotInvokeALateBusinessWrite() throws Exception {
        for (boolean revoke : List.of(false, true)) {
            String operation = prepare("Late write");
            int before = BACKEND.state().path("notes").asInt();
            var plan = new PendingPlan();
            pending = plan;
            try (var peer = peer("ticket-business", "tenant-a", "alice", true)) {
                String id = run(peer, "wait-before-write");
                assertTrue(plan.started.await(5, TimeUnit.SECONDS));
                if (revoke) store.revoke(peer.credentials.path("session_id").asText());
                else {
                    peer.interrupt(id);
                    peer.await("generation.cancelled");
                }
                assertTrue(
                        plan.cancelled.await(5, TimeUnit.SECONDS),
                        "in-flight model subscription must be cancelled");
                plan.result.tryEmitValue(
                        new Models.ChatChunk(
                                "",
                                List.of(
                                        new Models.ToolCall(
                                                "late_write",
                                                "function",
                                                new Models.FunctionCall(
                                                        "example_ticket_add_note",
                                                        "{\"operation_id\":\""
                                                                + operation
                                                                + "\"}")))));
                assertEquals("CANCELLED", store.run(id).status());
                assertTrue(
                        ledger.calls(peer.credentials.path("session_id").asText(), id).isEmpty());
                assertEquals(before, BACKEND.state().path("notes").asInt());
            }
        }
    }
}
