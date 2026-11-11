package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.streamagent.bootstrap.deployment.SandboxHealth;
import org.streamagent.worker.tools.*;

class SandboxHealthTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({SandboxSettings.class, SandboxBackendSettings.class})
    static class Settings {}

    @Test
    void gatewayAndRuntimeHealthRemainValidWithoutWorkerBackendBeans() {
        for (String role : java.util.List.of("gateway", "runtime"))
            new ApplicationContextRunner()
                    .withUserConfiguration(
                            Settings.class, SandboxBackend.class, SandboxHealth.class)
                    .withBean(ObjectMapper.class, ObjectMapper::new)
                    .withPropertyValues(
                            "agent.deployment.role=" + role, "agent.sandbox.enabled=true")
                    .run(
                            context -> {
                                assertNull(context.getStartupFailure());
                                assertTrue(context.getBeansOfType(SandboxBackend.class).isEmpty());
                                assertEquals(
                                        Status.UP,
                                        context.getBean(SandboxHealth.class).health().getStatus());
                            });
    }

    @Test
    void disabledWorkerIsHealthyAndDoesNotNeedADockerBinary() {
        new ApplicationContextRunner()
                .withUserConfiguration(Settings.class, SandboxBackend.class, SandboxHealth.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "agent.deployment.role=worker",
                        "agent.sandbox.enabled=false",
                        "agent.sandbox.docker-binary=nonexistent-test-binary")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    Status.UP,
                                    context.getBean(SandboxHealth.class).health().getStatus());
                            assertFalse(context.getBean(SandboxBackend.class).ready());
                        });
    }

    @Test
    void enabledWorkerHealthUsesCachedProbeStateAndRecovers() {
        var backend = mock(SandboxBackend.class);
        when(backend.enabled()).thenReturn(true);
        when(backend.snapshot())
                .thenReturn(
                        new SandboxBackend.Snapshot(false, null, "not_probed", 0),
                        new SandboxBackend.Snapshot(true, "daemon", "ready", 1));
        new ApplicationContextRunner()
                .withUserConfiguration(SandboxHealth.class)
                .withBean(SandboxBackend.class, () -> backend)
                .run(
                        context -> {
                            var health = context.getBean(SandboxHealth.class);
                            assertEquals(Status.DOWN, health.health().getStatus());
                            assertEquals(Status.UP, health.health().getStatus());
                        });
        verify(backend, times(2)).snapshot();
    }

    @Test
    void backendProbeOverridesBindAndUnsafeBoundsFailStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Settings.class);
        runner.withPropertyValues(
                        "agent.sandbox.backend.id=daemon-a",
                        "agent.sandbox.backend.probe-interval-ms=2000",
                        "agent.sandbox.backend.probe-timeout-ms=1000",
                        "agent.sandbox.backend.stale-after-ms=5000")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new SandboxBackendSettings("daemon-a", 2000, 1000, 5000),
                                    context.getBean(SandboxBackendSettings.class));
                        });
        for (String property :
                java.util.List.of(
                        "agent.sandbox.backend.id=invalid/backend",
                        "agent.sandbox.backend.probe-timeout-ms=0",
                        "agent.sandbox.backend.probe-interval-ms=0",
                        "agent.sandbox.backend.stale-after-ms=100"))
            runner.withPropertyValues(property)
                    .run(context -> assertNotNull(context.getStartupFailure()));
    }
}
