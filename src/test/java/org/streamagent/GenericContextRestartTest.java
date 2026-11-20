package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.GenericContextRetentionTest.*;
import static org.streamagent.domain.access.ContextResourceUsage.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.*;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Four foreground JVMs, hard exits before/after actual cleanup commit, isolated H2 file ledger. */
class GenericContextRestartTest {
    @Test
    void referenceAndBodyRetirementCrashTransactionsSurviveActualJvmRestartWithOneReceipt()
            throws Exception {
        var dir =
                Files.createTempDirectory(
                        Path.of(System.getProperty("java.io.tmpdir")), "context-crash-");
        try {
            for (String mode : List.of("init", "before", "after", "resume")) {
                var log = dir.resolve(mode + ".log");
                var p =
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
                if (!p.waitFor(40, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    throw new AssertionError("context restart timeout");
                }
                assertEquals(
                        mode.equals("before") ? 23 : mode.equals("after") ? 24 : 0,
                        p.exitValue(),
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
            String mode = args[0];
            var dir = Path.of(args[1]);
            if (mode.equals("init"))
                GenericRecoveryRestartTest.Probe.main(
                        new String[] {"init", "valid-result", dir.toString()});
            var source =
                    new DriverManagerDataSource(
                            "jdbc:h2:file:"
                                    + dir.resolve("ledger")
                                    + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
                            "sa",
                            "");
            var db = new JdbcTemplate(source);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var store =
                    new DurableStore(db, tx, ApiPlatformTest.JSON) {
                        public long now() {
                            return super.now() + 1200000;
                        }
                    };
            var security =
                    new SessionSecurity(
                            db,
                            ApiPlatformTest.JSON,
                            true,
                            "",
                            "",
                            "",
                            "",
                            "tenant_id",
                            "scope",
                            false,
                            true);
            var governance = new TenantGovernance(db, tx, true, 16, 1000000, 31000000);
            var agents =
                    new AgentConfiguration(
                            db,
                            tx,
                            ApiPlatformTest.JSON,
                            new ModelSettings(),
                            new ToolSettings(false, false, List.of(), 1, 1, 20000, 8000, 24000, ""),
                            16000,
                            1,
                            0);
            var access =
                    new ApiAccess(
                            db,
                            ApiPlatformTest.JSON,
                            agents,
                            governance,
                            new AdminAudit(db, ApiPlatformTest.JSON),
                            security,
                            tx);
            var resources =
                    new ContextResources(
                            db, access, new DurableStore(db, tx, ApiPlatformTest.JSON), governance);
            var p =
                    access.authenticate(
                            Files.readString(dir.resolve("credential.fixture")), "context:read");
            var ownerProvider = new OwnerProvider(db);
            ContextResourceUsage usage =
                    new ContextResourceUsage() {
                        public String id() {
                            return PROVIDER;
                        }

                        public Proof inspect(Resource r, long at, long floor) {
                            if (mode.equals("before"))
                                TransactionSynchronizationManager.registerSynchronization(
                                        new TransactionSynchronization() {
                                            public void beforeCommit(boolean readOnly) {
                                                Runtime.getRuntime().halt(23);
                                            }
                                        });
                            return Proof.EMPTY;
                        }

                        public Owner owner(Resource r, Reference ref, long at) {
                            return ownerProvider.owner(r, ref, at);
                        }
                    };
            var policies =
                    registry(
                            List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of(PROVIDER))),
                            usage);
            var references =
                    new ContextResourceReferences(
                            db,
                            resources,
                            access,
                            governance,
                            policies,
                            new DurableStore(db, tx, ApiPlatformTest.JSON));
            var owner =
                    new Reference(
                            PROVIDER, Kind.ARTIFACT, "owner", 1, ApiAccess.hash("ARTIFACT:owner"));
            if (mode.equals("init")) {
                dropReview(db);
                var r = ContextResourceRetentionTest.upload(resources, p, "restart");
                owner = ownerProvider.create(p, Kind.ARTIFACT, "owner", System.currentTimeMillis());
                references.bind(p, r, owner);
                ownerProvider.finish(owner, "COMPLETED", System.currentTimeMillis());
                ApiPlatformTest.JSON.writeValue(dir.resolve("resource.fixture").toFile(), r);
                db.execute("SHUTDOWN");
                return;
            }
            var r =
                    ApiPlatformTest.JSON.readValue(
                            dir.resolve("resource.fixture").toFile(), ContextResources.Ref.class);
            var cleaner = new ContextResourceRetention(db, tx, store, 0, 0, false, 32, 1000);
            ReflectionTestUtils.setField(cleaner, "policies", policies);
            if (mode.equals("before") || mode.equals("after")) {
                assertNotNull(
                        db.queryForObject(
                                "SELECT body FROM agent_api_context_resource", String.class));
                assertEquals(
                        0,
                        db.queryForObject(
                                "SELECT COUNT(*) FROM agent_context_retirement", Integer.class));
                assertEquals(1, cleaner.cleanup().purged());
                Runtime.getRuntime().halt(24);
            }
            assertNull(
                    db.queryForObject("SELECT body FROM agent_api_context_resource", String.class));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_retirement", Integer.class));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_reference", Integer.class));
            assertEquals(0, cleaner.cleanup().purged());
            assertEquals(
                    r.resource_id(),
                    ContextResourceRetentionTest.upload(resources, p, "restart").resource_id());
            references.bind(p, r, owner);
            assertEquals(r.sha256(), resources.metadata(p, r.resource_id()).get("sha256"));
            // No Run replay, epoch reset or history clearing accompanies resource maintenance.
            assertEquals(
                    "RUNNING", db.queryForObject("SELECT status FROM agent_run", String.class));
            assertEquals(
                    1, db.queryForObject("SELECT COUNT(*) FROM agent_run_attempt", Integer.class));
            db.execute("SHUTDOWN");
        }
    }
}
