package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelConfiguration;

class ModelRoleIsolationTest {
    ApplicationContextRunner context(String role, String mode) {
        return new ApplicationContextRunner()
                .withPropertyValues("agent.deployment.role=" + role)
                .withUserConfiguration(ModelConfiguration.class)
                .withBean(ModelCapacity.class, () -> org.mockito.Mockito.mock(ModelCapacity.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(
                        ModelSettings.class,
                        () -> {
                            var settings = new ModelSettings();
                            settings.setMode(mode);
                            return settings;
                        });
    }

    @Test
    void gatewayAndRuntimeDoNotConstructCompatibleProviderWithoutWorkerCredentials() {
        for (String role : java.util.List.of("gateway", "runtime"))
            context(role, "compatible")
                    .run(
                            ctx -> {
                                assertNull(ctx.getStartupFailure());
                                assertTrue(ctx.getBeansOfType(Models.class).isEmpty());
                            });
    }

    @Test
    void workerAndAllStillRequireTheConfiguredLiveModel() {
        for (String role : java.util.List.of("worker", "all"))
            context(role, "compatible").run(ctx -> assertNotNull(ctx.getStartupFailure()));
    }

    @Test
    void workerAndAllStillProvideFakeModels() {
        for (String role : java.util.List.of("worker", "all"))
            context(role, "fake")
                    .run(
                            ctx -> {
                                assertNull(ctx.getStartupFailure());
                                assertEquals("fake", ctx.getBean(Models.class).mode());
                            });
    }
}
