package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Hard process exits on either side of actual terminal/result transactions; isolated H2 file. */
class GenericRecoveryRestartTest {
    @ParameterizedTest
    @ValueSource(strings = {"failure", "invalid-result", "valid-result"})
    void hardCrashBeforeAndAfterTerminalOrResultCommitKeepsOneDurableOutcome(String scenario)
            throws Exception {
        Path dir =
                Files.createTempDirectory(
                        Path.of(System.getProperty("java.io.tmpdir")), "recovery-crash-");
        try {
            for (String mode : List.of("init", "before", "after", "resume")) {
                Path log = dir.resolve(mode + ".log");
                var child =
                        new ProcessBuilder(
                                        Path.of(System.getProperty("java.home"), "bin/java")
                                                .toString(),
                                        "-Xmx256m",
                                        "-cp",
                                        System.getProperty("java.class.path"),
                                        Probe.class.getName(),
                                        mode,
                                        scenario,
                                        dir.toString())
                                .redirectErrorStream(true)
                                .redirectOutput(log.toFile())
                                .start();
                if (!child.waitFor(40, TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                    throw new AssertionError("crash fixture timeout");
                }
                assertEquals(
                        mode.equals("before") ? 23 : mode.equals("after") ? 24 : 0,
                        child.exitValue(),
                        () -> {
                            try {
                                return Files.readString(log);
                            } catch (Exception e) {
                                return mode;
                            }
                        });
            }
        } finally {
            try (var files = Files.walk(dir)) {
                for (var p : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            String mode = args[0], scenario = args[1];
            Path dir = Path.of(args[2]);
            var json = new ObjectMapper();
            var source =
                    new DriverManagerDataSource(
                            "jdbc:h2:file:"
                                    + dir.resolve("ledger")
                                    + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
                            "sa",
                            "");
            if (mode.equals("init"))
                org.flywaydb.core.Flyway.configure().dataSource(source).load().migrate();
            var db = new JdbcTemplate(source);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var store = new DurableStore(db, tx, json);
            var security =
                    new SessionSecurity(
                            db, json, true, "", "", "", "", "tenant_id", "scope", false, true);
            var governance = new TenantGovernance(db, tx, true, 16, 1000000, 31000000);
            var audit = new AdminAudit(db, json);
            var agents =
                    new AgentConfiguration(
                            db,
                            tx,
                            json,
                            new ModelSettings(),
                            new ToolSettings(false, false, List.of(), 1, 1, 20000, 8000, 24000, ""),
                            16000,
                            1,
                            0);
            var access = new ApiAccess(db, json, agents, governance, audit, security, tx);
            var catalog = new ExecutionCatalog(db, json, governance, new ModelSettings(), audit);
            ReflectionTestUtils.setField(access, "executionCatalog", catalog);
            var tasks = new ApiTasks(access, db, json, store, governance);
            var events = new ApiTaskEvents(access, tasks, db, store, tx, governance);
            var schedules = new ApplicationSchedules(db, tx, access, audit);
            ReflectionTestUtils.setField(schedules, "wheelEnabled", false);
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("access", access);
            beans.registerSingleton("tasks", tasks);
            beans.registerSingleton("events", events);
            beans.registerSingleton("schedules", schedules);
            ReflectionTestUtils.setField(
                    security, "apiClients", beans.getBeanProvider(ApiAccess.class));
            ReflectionTestUtils.setField(
                    agents, "apiClients", beans.getBeanProvider(ApiAccess.class));
            ReflectionTestUtils.setField(store, "security", security);
            ReflectionTestUtils.setField(store, "governance", governance);
            ReflectionTestUtils.setField(store, "agents", agents);
            ReflectionTestUtils.setField(store, "apiTasks", beans.getBeanProvider(ApiTasks.class));
            ReflectionTestUtils.setField(
                    store, "apiEvents", beans.getBeanProvider(ApiTaskEvents.class));
            if (mode.equals("init")) {
                agents.create(
                        new AgentConfiguration.Configuration(
                                "generate",
                                0,
                                "Generate",
                                "Return a JSON object.",
                                true,
                                16000,
                                0,
                                1,
                                16000,
                                2048,
                                64000,
                                List.of(),
                                1,
                                0,
                                0),
                        "fixture");
                access.register(
                        new ApiAccess.Capability(
                                "generate.text",
                                "1",
                                "generate",
                                json.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}"),
                                json.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}"),
                                120),
                        "fixture");
                access.save(
                        new ApiAccess.Client(
                                "alpha",
                                "Alpha",
                                "test",
                                true,
                                0,
                                Set.of("generate.text@1"),
                                ApiAccess.SCOPES,
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "fixture");
                Files.writeString(
                        dir.resolve("credential.fixture"),
                        access.issue(
                                        "alpha",
                                        new ApiAccess.KeyRequest(
                                                ApiAccess.SCOPES,
                                                System.currentTimeMillis() + 3600000),
                                        "fixture")
                                .apiKey());
            }
            String credential = Files.readString(dir.resolve("credential.fixture"));
            var p = access.authenticate(credential, "tasks:create");
            if (mode.equals("init")) {
                var request =
                        tasks.request(
                                json.valueToTree(
                                        Map.of(
                                                "capability_id",
                                                "generate.text",
                                                "capability_version",
                                                "1",
                                                "input",
                                                Map.of("text", "offline"))));
                String task = (String) tasks.submit(p, "recovery-crash-once", request).get("id");
                String id =
                        db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                task);
                var owner = store.claim(id, "old-owner", 600000);
                Files.writeString(dir.resolve("task.fixture"), task);
                json.writeValue(dir.resolve("owner.fixture").toFile(), owner);
                return;
            }
            String task = Files.readString(dir.resolve("task.fixture"));
            var owner =
                    json.readValue(dir.resolve("owner.fixture").toFile(), DurableStore.Run.class);
            if (mode.equals("before") || mode.equals("after")) {
                assertEquals("RUNNING", store.run(owner.id()).status());
                assertTrue(RunRecoveryDecisions.read(db, owner.id(), 8).isEmpty());
                Runnable finish =
                        () -> {
                            if (scenario.equals("failure"))
                                store.fail(owner, ModelFailure.http(503));
                            else
                                store.complete(
                                        owner,
                                        scenario.equals("valid-result")
                                                ? "{\"answer\":\"committed result\"}"
                                                : "PRIVATE_INVALID_RESULT");
                        };
                if (mode.equals("before"))
                    store.sessionTransaction(
                            owner.sessionId(),
                            () -> {
                                finish.run();
                                Runtime.getRuntime().halt(23);
                                return null;
                            });
                finish.run();
                Runtime.getRuntime().halt(24);
            }
            var rows = RunRecoveryDecisions.read(db, owner.id(), 8);
            String expectedStatus = scenario.equals("failure") ? "FAILED" : "COMPLETED";
            assertEquals(expectedStatus, store.run(owner.id()).status());
            assertEquals(scenario.equals("valid-result") ? 0 : 1, rows.size());
            String expectedError =
                    scenario.equals("failure")
                            ? "MODEL_UPSTREAM_UNAVAILABLE"
                            : scenario.equals("invalid-result") ? "RESULT_SCHEMA_INVALID" : null;
            assertEquals(expectedError, tasks.view(p, task).get("error"));
            if (expectedError != null)
                assertEquals(expectedError, rows.getFirst().get("original_code"));
            assertFalse(rows.toString().contains("PRIVATE_INVALID_RESULT"));
            store.fail(owner, ModelFailure.http(401));
            store.complete(owner, "{\"answer\":\"late result\"}");
            assertEquals(expectedError, tasks.view(p, task).get("error"));
            assertEquals(expectedStatus, store.run(owner.id()).status());
            assertEquals(
                    1, db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type IN ('task.completed','task.failed')",
                            Integer.class,
                            task));
            if (scenario.equals("valid-result"))
                assertEquals(
                        "committed result",
                        ((com.fasterxml.jackson.databind.JsonNode)
                                        tasks.result(p, task).get("data"))
                                .path("answer")
                                .asText());
            db.execute("SHUTDOWN");
        }
    }
}
