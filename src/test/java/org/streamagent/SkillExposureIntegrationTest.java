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
import org.springframework.test.context.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.ToolLedger;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Tag("skill-policy")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:skill-exposure;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=false",
            "agent.tools.allowed=math_calculate,memory_put",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.worker.drain-ms=0"
        })
@Import(SkillExposureIntegrationTest.Planning.class)
class SkillExposureIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String MARKER = "PRIVATE_SKILL_GUIDANCE", WRITE_MARKER = "HIDDEN_WRITE_SKILL";
    static final Map<String, List<Models.Message>> REQUESTS = new ConcurrentHashMap<>();
    static final Map<String, List<String>> TOOLS = new ConcurrentHashMap<>();
    static final Path CONFIG = catalog();

    static Path catalog() {
        try {
            var path = Files.createTempFile("skill-exposure-", ".json");
            var definitions =
                    List.of(
                            Map.of(
                                    "id",
                                    "math_guidance",
                                    "revision",
                                    3,
                                    "name",
                                    "Math guidance",
                                    "instructions",
                                    MARKER + "x".repeat(1600),
                                    "enabled",
                                    true,
                                    "allowedAgents",
                                    List.of("skills-agent"),
                                    "requiredTools",
                                    List.of("math_calculate"),
                                    "requiredPermissions",
                                    List.of("business:read")),
                            Map.of(
                                    "id",
                                    "write_guidance",
                                    "revision",
                                    1,
                                    "name",
                                    "Write guidance",
                                    "instructions",
                                    WRITE_MARKER,
                                    "enabled",
                                    true,
                                    "allowedAgents",
                                    List.of("skills-agent"),
                                    "requiredTools",
                                    List.of("memory_put"),
                                    "requiredPermissions",
                                    List.of("tools:write")));
            Files.writeString(
                    path, JSON.writeValueAsString(Map.of("version", 1, "skills", definitions)));
            return path;
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("agent.skills.config", CONFIG::toString);
    }

    @TestConfiguration
    static class Planning {
        @Bean
        @Primary
        Models skillModel() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    String query =
                            messages.stream()
                                    .filter(m -> m.role().equals("user"))
                                    .reduce((a, b) -> b)
                                    .orElseThrow()
                                    .content();
                    REQUESTS.put(query, List.copyOf(messages));
                    TOOLS.put(query, tools.stream().map(t -> t.function().name()).toList());
                    if (query.equals("attempt-write")
                            && messages.stream().noneMatch(m -> m.role().equals("tool")))
                        return Flux.just(
                                new ChatChunk(
                                        "",
                                        List.of(
                                                new ToolCall(
                                                        "forbidden-write",
                                                        "function",
                                                        new FunctionCall(
                                                                "memory_put",
                                                                "{\"key\":\"forbidden\",\"text\":\"not"
                                                                    + " allowed\",\"ttl_seconds\":0}")))));
                    return Flux.just(new ChatChunk("answer", List.of()));
                }

                public Flux<String> chat(List<Message> messages) {
                    return chat(messages, List.of()).map(ChatChunk::content);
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
    @Autowired JdbcTemplate db;
    @Autowired ToolLedger ledger;

    @BeforeAll
    void agents() {
        for (String id : List.of("skills-agent", "other-agent"))
            agents.create(
                    new AgentConfiguration.Configuration(
                            id,
                            0,
                            id,
                            "Use only authorized tools.",
                            true,
                            4000,
                            0,
                            1,
                            16000,
                            128,
                            64000,
                            List.of("math_calculate"),
                            3,
                            0,
                            0),
                    "fixture-admin");
    }

    WirePeer peer(String agent, String scopes) throws Exception {
        String jwt =
                SessionSecurityTest.token(
                        "tenant-a",
                        "alice",
                        "runs:read runs:execute " + scopes,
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

    String execute(WirePeer peer, String text) throws Exception {
        peer.text(text);
        String run = peer.await("generation.started").path("run_id").asText();
        peer.await("generation.completed");
        return run;
    }

    static String scopes() {
        return "tool:math_calculate skill:math_guidance business:read";
    }

    @Test
    void onlyEligibleSkillsReachTheModelAndDoNotGrantAdditionalTools() throws Exception {
        var cases =
                List.of(
                        new String[] {"skills-agent", scopes(), "eligible"},
                        new String[] {
                            "skills-agent", "tool:math_calculate business:read", "no-skill"
                        },
                        new String[] {
                            "skills-agent", "skill:math_guidance business:read", "no-tool"
                        },
                        new String[] {
                            "skills-agent", "tool:math_calculate skill:math_guidance", "no-extra"
                        },
                        new String[] {"other-agent", scopes(), "other-agent"});
        for (var c : cases)
            try (var peer = peer(c[0], c[1])) {
                String run = execute(peer, c[2]);
                String sent = JSON.writeValueAsString(REQUESTS.get(c[2]));
                assertEquals(c[2].equals("eligible"), sent.contains(MARKER));
                var provenance =
                        JSON.readTree(
                                db.queryForObject(
                                        "SELECT provenance FROM agent_run_context WHERE run_id=?",
                                        String.class,
                                        run));
                assertEquals(c[2].equals("eligible") ? 1 : 0, provenance.path("skills").size());
                assertFalse(provenance.toString().contains(MARKER));
            }
        assertTrue(
                TOOLS.get("no-skill").contains("math_calculate"),
                "missing skill scope must not revoke independently authorized tools");
    }

    @Test
    void writeSkillCannotBypassAgentOrDeploymentWriteRestrictions() throws Exception {
        try (var peer =
                peer(
                        "skills-agent",
                        scopes() + " skill:write_guidance tool:memory_put tools:write")) {
            String run = execute(peer, "attempt-write");
            String sent = JSON.writeValueAsString(REQUESTS.get("attempt-write"));
            assertTrue(sent.contains(MARKER));
            assertFalse(sent.contains(WRITE_MARKER));
            assertFalse(TOOLS.get("attempt-write").contains("memory_put"));
            assertEquals(
                    "FAILED",
                    ledger.calls(peer.credentials.path("session_id").asText(), run)
                            .getFirst()
                            .get("status"));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_memory WHERE session_id=?",
                            Integer.class,
                            peer.credentials.path("session_id").asText()));
        }
    }

    @Test
    void skillGuidanceCountsTowardContextBudgetAndFailureDoesNotLeakScope() throws Exception {
        String huge = "q".repeat(3000);
        try (var peer = peer("skills-agent", scopes())) {
            peer.text(huge);
            peer.await("generation.started");
            peer.await("generation.failed");
            assertFalse(
                    REQUESTS.containsKey(huge),
                    "over-budget guidance/input must be rejected before model I/O");
            execute(peer, "after-budget-failure");
            assertTrue(
                    JSON.writeValueAsString(REQUESTS.get("after-budget-failure")).contains(MARKER));
        }
        try (var peer = peer("skills-agent", "tool:math_calculate business:read")) {
            execute(peer, "independent-run");
            assertFalse(JSON.writeValueAsString(REQUESTS.get("independent-run")).contains(MARKER));
        }
    }
}
