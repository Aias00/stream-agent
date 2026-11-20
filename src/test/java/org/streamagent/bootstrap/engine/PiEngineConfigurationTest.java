package org.streamagent.bootstrap.engine;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.streamagent.domain.execution.ExecutionEngine;

import java.nio.file.*;

class PiEngineConfigurationTest {
    @TempDir Path root;

    @Test
    void disabledByDefaultDoesNotRequireRuntimeOrDatabaseBeans() {
        new ApplicationContextRunner()
                .withUserConfiguration(PiEngineConfiguration.class)
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(0, context.getBeansOfType(ExecutionEngine.class).size());
                        });
    }

    @Test
    void enablingWithoutTrialOptInFailsClosed() {
        new ApplicationContextRunner()
                .withUserConfiguration(PiEngineConfiguration.class)
                .withPropertyValues(
                        "agent.execution.pi.enabled=true",
                        "agent.execution.engines.enabled=true",
                        "agent.execution.engines.allowed=pi@1.5.2")
                .run(
                        context -> {
                            Throwable failure = context.getStartupFailure();
                            assertNotNull(failure);
                            while (failure.getCause() != null) failure = failure.getCause();
                            assertTrue(failure.getMessage().contains("local trial opt-in"));
                        });
    }

    PiEngineProperties settings(Path cli) {
        var p = new PiEngineProperties();
        p.setEnabled(true);
        p.setLocalTrialsEnabled(true);
        p.setNode("/bin/sh");
        p.setCli(cli.toString());
        p.setWorkingRoot(root.resolve("runs").toString());
        return p;
    }

    @Test
    void versionProbeIsPinnedAndLeavesNoProbeDirectory() throws Exception {
        var cli = root.resolve("pi.sh");
        Files.writeString(cli, "printf '1.5.2\\n'\n");
        var p = settings(cli);
        p.validate();
        PiEngineConfiguration.verifyVersion(p);
        try (var paths = Files.list(Path.of(p.getWorkingRoot()))) {
            assertEquals(0, paths.count());
        }
        Files.writeString(cli, "printf '0.0.0\\n'\n");
        assertThrows(IllegalArgumentException.class, () -> PiEngineConfiguration.verifyVersion(p));
    }

    @Test
    void inheritedOutputDoesNotHoldVersionProbeOpen() throws Exception {
        var cli = root.resolve("inherited.sh");
        Files.writeString(cli, "sleep 2 &\nprintf '1.5.2\\n'\n");
        var p = settings(cli);
        assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(1), () -> PiEngineConfiguration.verifyVersion(p));
    }

    @Test
    void oversizedVersionOutputIsRejectedAndRemoved() throws Exception {
        var cli = root.resolve("large.sh");
        Files.writeString(cli, "printf '%05000d' 1\n");
        var p = settings(cli);
        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PiEngineConfiguration.verifyVersion(p));
        assertTrue(failure.getMessage().contains("exceeds limit"));
        try (var paths = Files.list(Path.of(p.getWorkingRoot()))) {
            assertEquals(0, paths.count());
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.MAC)
    void containerExecutionFailsAtStartupOnUnsupportedHost() throws Exception {
        var cli = root.resolve("probe.sh");
        Files.writeString(cli, "exit 0\n");
        new ApplicationContextRunner()
                .withUserConfiguration(PiEngineConfiguration.class)
                .withPropertyValues(
                        "agent.execution.pi.enabled=true",
                        "agent.execution.pi.local-trials-enabled=true",
                        "agent.execution.pi.container-execution-enabled=true",
                        "agent.execution.pi.container-trials-enabled=true",
                        "agent.execution.pi.node=/bin/sh",
                        "agent.execution.pi.cli=" + cli,
                        "agent.execution.pi.working-root=" + root.resolve("runs"),
                        "agent.execution.engines.enabled=true",
                        "agent.execution.engines.allowed=pi@1.5.2")
                .run(
                        context -> {
                            Throwable failure = context.getStartupFailure();
                            assertNotNull(failure);
                            while (failure.getCause() != null) failure = failure.getCause();
                            assertTrue(failure.getMessage().contains("Linux Worker"));
                        });
    }

    @Test
    void invalidLimitsAndRelativePathsAreRejected() throws Exception {
        var cli = root.resolve("pi.sh");
        Files.writeString(cli, "exit 0\n");
        var p = settings(cli);
        p.setStartupTimeoutMs(0);
        assertThrows(IllegalArgumentException.class, p::validate);
        p.setStartupTimeoutMs(5000);
        p.setWorkingRoot("relative");
        assertThrows(IllegalArgumentException.class, p::validate);
    }
}
