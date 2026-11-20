package org.streamagent.bootstrap.engine;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.streamagent.worker.engine.EngineContainerLifecycle;

class PiContainerTrialConfigurationTest {
    @Test
    void disabledByDefaultRequiresNoDockerOrDatabase() {
        new ApplicationContextRunner()
                .withUserConfiguration(PiContainerTrialConfiguration.class)
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    0,
                                    context.getBeansOfType(EngineContainerLifecycle.class).size());
                        });
    }

    ApplicationContextRunner enabled() {
        return new ApplicationContextRunner()
                .withUserConfiguration(PiContainerTrialConfiguration.class)
                .withPropertyValues("agent.execution.pi.container-trials-enabled=true");
    }

    @Test
    void explicitTrialOptInIsRequiredBeforeDockerAccess() {
        enabled()
                .run(
                        context -> {
                            Throwable failure = context.getStartupFailure();
                            assertNotNull(failure);
                            while (failure.getCause() != null) failure = failure.getCause();
                            assertTrue(failure.getMessage().contains("trial opt-in"));
                        });
    }

    @Test
    void invalidScanDelayIsRejectedBeforeDockerAccess() {
        enabled()
                .withPropertyValues(
                        "agent.execution.pi.local-trials-enabled=true",
                        "agent.execution.pi.container-recovery-delay-ms=0")
                .run(
                        context -> {
                            Throwable failure = context.getStartupFailure();
                            assertNotNull(failure);
                            while (failure.getCause() != null) failure = failure.getCause();
                            assertTrue(failure.getMessage().contains("recovery delay"));
                        });
    }
}
