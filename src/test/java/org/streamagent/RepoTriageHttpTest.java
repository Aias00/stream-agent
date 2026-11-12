package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs the independent Python backend across real HTTP, WorkItems, Task and Worker boundaries. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.work-items-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.tts-enabled=false",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "spring.datasource.url=jdbc:h2:mem:repo-triage-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(RepoTriageHttpTest.FixtureModels.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RepoTriageHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger CALLS = new AtomicInteger();
    static final List<String> INPUTS = new java.util.concurrent.CopyOnWriteArrayList<>();

    @org.springframework.boot.test.context.TestConfiguration
    static class FixtureModels {
        @Bean
        @Primary
        Models fixture() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    CALLS.incrementAndGet();
                    String input =
                            messages.stream()
                                    .filter(m -> m.role().equals("user"))
                                    .map(Message::content)
                                    .reduce("", String::concat);
                    INPUTS.add(input);
                    boolean question =
                            input.contains("ISSUE")
                                    && !input.contains("Human answer:")
                                    && !input.contains("Updated reproduction confirmed");
                    var result =
                            JSON.createObjectNode()
                                    .put("summary", "Bounded evidence reviewed")
                                    .put("category", "BUG")
                                    .put("priority", "P2")
                                    .put("decision", question ? "NEEDS_INPUT" : "RECOMMENDATION")
                                    .put(
                                            "question",
                                            question ? "Which version and reproduction steps?" : "")
                                    .put(
                                            "reply_draft",
                                            "Please review the recommendation before posting.");
                    result.set("next_steps", JSON.createArrayNode().add("Verify the reproduction"));
                    result.set(
                            "evidence", JSON.createArrayNode().add("Synthetic repository fixture"));
                    return Flux.just(result.toString());
                }

                public Mono<String> transcribe(byte[] bytes) {
                    return Mono.just("fixture");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "repo-triage-fixture";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ApplicationTenants tenants;
    @Autowired JdbcTemplate db;
    @TempDir Path directory;
    String key;

    JsonNode python(String... args) throws Exception {
        var command =
                new ArrayList<>(
                        List.of(
                                "python3",
                                "examples/repo-triage/triage.py",
                                "--db",
                                directory.resolve("inbox.sqlite").toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("AGENT_API_URL", "http://127.0.0.1:" + port);
        if (key != null) builder.environment().put("AGENT_API_KEY", key);
        builder.environment().put("AGENT_BUSINESS_TENANT", "engineering");
        builder.environment().put("AGENT_BUSINESS_SUBJECT", "triage-bot");
        var process = builder.start();
        assertTrue(process.waitFor(25, TimeUnit.SECONDS), "Python client timeout");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        return JSON.readTree(output);
    }

    @Test
    void collectsDeduplicatesClarifiesResumesAndAcceptsWithoutGithubWrites() throws Exception {
        Path root = Path.of("examples/repo-triage");
        var bootstrapCommand =
                List.of(
                        "python3",
                        root.resolve("bootstrap.py").toString(),
                        "--directory",
                        directory.resolve("registration").toString(),
                        "--subject",
                        "triage-bot",
                        "--version",
                        "1");
        for (int repeat = 0; repeat < 2; repeat++) {
            var builder = new ProcessBuilder(bootstrapCommand).redirectErrorStream(true);
            builder.environment().put("AGENT_API_URL", "http://127.0.0.1:" + port);
            builder.environment().put("AGENT_ADMIN_KEY", AdminConsoleSecurityTest.KEY);
            var process = builder.start();
            assertTrue(process.waitFor(25, TimeUnit.SECONDS));
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            assertEquals("READY", JSON.readTree(output).path("status").asText());
        }
        key =
                JSON.readTree(directory.resolve("registration/adapter-env.json").toFile())
                        .path("AGENT_API_KEY")
                        .asText();
        assertFalse(key.isBlank());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_api_key", Integer.class));
        var policy = tenants.get("repo-triage-development");
        var limits = new ApplicationTenants.Limits(16, 4, 1000, 1000000, 31000000);
        tenants.save(
                new ApplicationTenants.Policy(
                        "repo-triage-development",
                        true,
                        true,
                        policy.revision(),
                        limits,
                        limits,
                        100,
                        100),
                "fixture");
        int baseline = CALLS.get();
        assertEquals(
                2,
                python("import", root.resolve("sample-snapshots.json").toString())
                        .path("new_events")
                        .asInt());
        assertEquals(
                0,
                python("import", root.resolve("sample-snapshots.json").toString())
                        .path("new_events")
                        .asInt());
        await().atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(
                        () -> {
                            python("process");
                            var statuses = python("status");
                            assertEquals("WAITING", statuses.get(0).path("state").asText());
                            assertEquals("DONE", statuses.get(1).path("state").asText());
                        });
        assertEquals(baseline + 2, CALLS.get());
        var update =
                JSON.readTree(root.resolve("sample-snapshots.json").toFile()).get(0).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) update)
                .put("body", "Updated reproduction confirmed, version 2");
        Path updateFile = directory.resolve("update.json");
        JSON.writeValue(updateFile.toFile(), List.of(update));
        assertEquals(1, python("import", updateFile.toString()).path("new_events").asInt());
        var answer =
                python(
                        "answer",
                        "--repo",
                        "example/project",
                        "--number",
                        "12",
                        "--text",
                        "Version 2, reproduction confirmed after reconnect",
                        "--key",
                        "answer-1");
        assertEquals(
                answer,
                python(
                        "answer",
                        "--repo",
                        "example/project",
                        "--number",
                        "12",
                        "--text",
                        "Version 2, reproduction confirmed after reconnect",
                        "--key",
                        "answer-1"));
        await().atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(
                        () -> {
                            python("process");
                            var statuses = python("status");
                            assertEquals(4, statuses.size());
                            assertEquals("ANSWERED", statuses.get(0).path("state").asText());
                            assertEquals(
                                    "DONE",
                                    statuses.get(2).path("state").asText(),
                                    statuses.toString());
                            assertEquals(
                                    "DONE",
                                    statuses.get(3).path("state").asText(),
                                    statuses.toString());
                        });
        assertEquals(0, python("import", updateFile.toString()).path("new_events").asInt());
        assertTrue(
                INPUTS.get(baseline + 2).contains("Human answer:"),
                "Answer must precede queued GitHub update");
        for (String number : List.of("12", "34"))
            assertEquals(
                    "ENDED",
                    python(
                                    "accept",
                                    "--repo",
                                    "example/project",
                                    "--number",
                                    number,
                                    "--text",
                                    "Operator accepted the local recommendation",
                                    "--key",
                                    "accept-" + number)
                            .path("status")
                            .asText());
        var idle = python("process");
        assertEquals(1, idle.size(), idle.toString());
        assertEquals("DISPATCH_STATUS", idle.get(0).path("state").asText());
        assertEquals(0, idle.get(0).path("counts").path("reservations_null").asInt());
        assertFalse(idle.get(0).path("counts").path("dispatch_paused").asBoolean());
        assertEquals(baseline + 4, CALLS.get());
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_work_item WHERE status='ENDED'",
                        Integer.class));
        assertEquals(4, db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        var manual =
                python(
                        "reanalyze",
                        "--repo",
                        "example/project",
                        "--number",
                        "34",
                        "--key",
                        "source-review-1",
                        "--reason",
                        "Review using the available bounded evidence");
        assertFalse(manual.path("replayed").asBoolean());
        assertTrue(
                python(
                                "reanalyze",
                                "--repo",
                                "example/project",
                                "--number",
                                "34",
                                "--key",
                                "source-review-1",
                                "--reason",
                                "Review using the available bounded evidence")
                        .path("replayed")
                        .asBoolean());
        await().atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(
                        () -> {
                            python("process");
                            var statuses = python("status");
                            assertEquals(
                                    "DONE",
                                    statuses.get(statuses.size() - 1).path("state").asText());
                        });
        assertEquals(baseline + 5, CALLS.get());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM agent_work_item", Integer.class));
        assertEquals(5, db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
    }
}
