package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Two genuinely separate JVMs share an isolated H2 file ledger and original fixture credential. */
class GenericDispatchRestartTest {
    @Test
    void committedSlotAndFrozenAuthoritySurviveActualJvmRestartWithoutDuplicateTaskOrEngine()
            throws Exception {
        var dir =
                Files.createTempDirectory(
                        Path.of(System.getProperty("java.io.tmpdir")), "dispatch-restart-");
        try {
            for (String mode : List.of("prepare", "resume")) {
                var log = dir.resolve(mode + ".log");
                var process =
                        new ProcessBuilder(
                                        Path.of(System.getProperty("java.home"), "bin/java")
                                                .toString(),
                                        "-Xmx256m",
                                        "-cp",
                                        System.getProperty("java.class.path"),
                                        Probe.class.getName(),
                                        mode,
                                        dir.toString())
                                .redirectErrorStream(true)
                                .redirectOutput(log.toFile())
                                .start();
                if (!process.waitFor(40, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new AssertionError("restart fixture process exceeded deadline");
                }
                assertEquals(
                        0,
                        process.exitValue(),
                        () -> {
                            try {
                                return Files.readString(log);
                            } catch (Exception e) {
                                return mode;
                            }
                        });
            }
            var db =
                    new JdbcTemplate(
                            new DriverManagerDataSource(
                                    "jdbc:h2:file:"
                                            + dir.resolve("ledger")
                                            + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
                                    "sa",
                                    ""));
            assertEquals(
                    1, db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(
                    "COMPLETED", db.queryForObject("SELECT status FROM agent_run", String.class));
            assertEquals(
                    "TASK_ACCEPTED",
                    db.queryForObject(
                            "SELECT code FROM agent_application_schedule_run", String.class));
            assertEquals(
                    1,
                    db.queryForObject("SELECT COUNT(*) FROM agent_schedule_task", Integer.class));
            db.execute("SHUTDOWN");
        } finally {
            try (var files = Files.walk(dir)) {
                for (var p : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            boolean prepare = args[0].equals("prepare");
            Path dir = Path.of(args[1]);
            var json = new ObjectMapper();
            var source =
                    new DriverManagerDataSource(
                            "jdbc:h2:file:"
                                    + dir.resolve("ledger")
                                    + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
                            "sa",
                            "");
            if (prepare) org.flywaydb.core.Flyway.configure().dataSource(source).load().migrate();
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
            if (prepare) {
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
            var registration =
                    new CapabilityScheduleRegistration() {
                        public Contract contract() {
                            return new Contract(
                                    "capability:restart",
                                    "alpha",
                                    "",
                                    "",
                                    "Synthetic restart fixture",
                                    "generate.text",
                                    "1",
                                    1,
                                    true,
                                    Set.of(),
                                    null);
                        }

                        public ApiAccess.Principal authenticate() {
                            return access.authenticateControlPlane(
                                    credential, "schedules:execute", "", "");
                        }
                    };
            var handler =
                    new CapabilityScheduleJobs(
                            db,
                            access,
                            tasks,
                            json,
                            governance,
                            beans.getBeanProvider(ApplicationSchedules.class),
                            beans.getBeanProvider(ExecutionAdmissions.class),
                            List.of(registration));
            var registry = new ApplicationScheduleJobs(List.of(handler));
            beans.registerSingleton("registry", registry);
            var admission =
                    new ScheduleExecutionAdmission(
                            db, json, beans.getBeanProvider(ApplicationScheduleJobs.class), access);
            var admissions = new ExecutionAdmissions(db, List.of(admission));
            beans.registerSingleton("admissions", admissions);
            ReflectionTestUtils.setField(schedules, "jobs", registry);
            ReflectionTestUtils.setField(store, "businessAdmissions", admissions);
            ApplicationScheduleJobs.Selection selection;
            if (prepare) {
                var input = json.valueToTree(Map.of("text", "offline restart fixture"));
                schedules.configure(
                        "alpha",
                        "job",
                        new ApplicationSchedules.Editable(
                                0,
                                "capability:restart",
                                "",
                                "",
                                false,
                                "FIXED_INTERVAL",
                                30,
                                null,
                                "UTC",
                                "BLOCK",
                                "capability.call",
                                1,
                                input),
                        "fixture");
                schedules.configure(
                        "alpha",
                        "job",
                        new ApplicationSchedules.Editable(
                                1,
                                "capability:restart",
                                "",
                                "",
                                true,
                                "FIXED_INTERVAL",
                                30,
                                null,
                                "UTC",
                                "BLOCK",
                                "capability.call",
                                1,
                                input),
                        "fixture");
                long due = store.now() - 1000;
                db.update("UPDATE agent_application_schedule SET next_run_at=?", due);
                ReflectionTestUtils.invokeMethod(
                        schedules,
                        "markReady",
                        new ApplicationSchedules.Due("alpha", "job", 2, due));
                selection =
                        new ApplicationScheduleJobs.Selection(
                                "alpha",
                                "job",
                                2,
                                due,
                                "capability:restart",
                                "capability.call",
                                "",
                                "");
                Files.writeString(
                        dir.resolve("selection.json"), json.writeValueAsString(selection));
            } else
                selection =
                        json.readValue(
                                Files.readString(dir.resolve("selection.json")),
                                ApplicationScheduleJobs.Selection.class);
            registry.execute(selection);
            new RegisteredScheduleExecutor(db, registry).executeReady();
            assertEquals(
                    1, db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_application_schedule_run", Integer.class));
            if (!prepare) {
                String run = db.queryForObject("SELECT run_id FROM agent_api_task", String.class);
                var claimed = store.claim(run, "restarted-jvm", 60000);
                assertNotNull(claimed);
                store.complete(claimed, "{\"answer\":\"restart completed\"}");
                assertEquals("COMPLETED", store.run(run).status());
            }
            db.execute("SHUTDOWN");
        }
    }
}
