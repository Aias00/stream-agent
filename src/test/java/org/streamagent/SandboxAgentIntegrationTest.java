package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.ToolLedger;

import reactor.core.publisher.*;

import java.util.*;

@EnabledIfEnvironmentVariable(named = "SANDBOX_TEST_ENABLED", matches = "true")
@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:sandbox-agent;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=true",
            "agent.tools.allowed=sandbox_execute",
            "agent.sandbox.enabled=true"
        })
@Import(SandboxAgentIntegrationTest.Planner.class)
class SandboxAgentIntegrationTest {
    @TestConfiguration
    static class Planner {
        @Bean
        @Primary
        Models sandboxPlanner() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    if (messages.stream().anyMatch(m -> m.role().equals("tool")))
                        return chat(messages).map(text -> new ChatChunk(text, List.of()));
                    return Flux.just(
                            new ChatChunk(
                                    "",
                                    List.of(
                                            new ToolCall(
                                                    "call_python",
                                                    "function",
                                                    new FunctionCall(
                                                            "sandbox_execute",
                                                            "{\"code\":\"print(6 * 7)\"}")))));
                }

                public Flux<String> chat(List<Message> messages) {
                    assertTrue(
                            messages.stream()
                                    .anyMatch(
                                            m ->
                                                    m.role().equals("tool")
                                                            && m.content().contains("42")));
                    return Flux.just("42");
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
    @Autowired ToolLedger ledger;
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    @Autowired org.streamagent.worker.tools.SandboxBackend sandboxBackend;

    @Test
    void executesModelSandboxRequestAndAuditsResult() throws Exception {
        AgentAclTestSupport.grant(
                agentAcl, "default", "", "", java.util.List.of("sandbox_execute"));
        org.awaitility.Awaitility.await()
                .atMost(java.time.Duration.ofSeconds(30))
                .until(sandboxBackend::ready);
        try (var peer = new WirePeer(port)) {
            peer.text("计算 6 * 7");
            String run = peer.await("generation.started").path("run_id").asText();
            assertEquals("42", peer.await("text.final").path("text").asText());
            peer.await("generation.completed");
            var calls = ledger.calls(peer.credentials.path("session_id").asText(), run);
            assertEquals("COMPLETED", calls.getFirst().get("status"));
            assertTrue(calls.getFirst().get("result_json").toString().contains("42"));
        }
    }
}
