package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.streamagent.worker.tools.examples.*;

@Tag("business-reference")
@Tag("configuration")
class ExampleBusinessConfigurationTest {
    @Test
    void exampleAdaptersAreAbsentUnlessExplicitlyEnabledOnAWorker() {
        new ApplicationContextRunner()
                .withUserConfiguration(ExampleBusinessConfiguration.class)
                .run(
                        c -> {
                            assertNull(c.getStartupFailure());
                            assertTrue(c.getBeansOfType(ReferenceBusinessClient.class).isEmpty());
                        });
        for (String role : java.util.List.of("gateway", "runtime"))
            new ApplicationContextRunner()
                    .withUserConfiguration(ExampleBusinessConfiguration.class)
                    .withPropertyValues(
                            "agent.deployment.role=" + role, "agent.examples.business.enabled=true")
                    .run(
                            c -> {
                                assertNull(c.getStartupFailure());
                                assertTrue(
                                        c.getBeansOfType(ReferenceBusinessClient.class).isEmpty());
                            });
    }

    @Test
    void enabledExamplesRejectUnauthenticatedDeployment() {
        new ApplicationContextRunner()
                .withUserConfiguration(ExampleBusinessConfiguration.class)
                .withBean(
                        com.fasterxml.jackson.databind.ObjectMapper.class,
                        com.fasterxml.jackson.databind.ObjectMapper::new)
                .withBean(
                        org.streamagent.worker.tools.ToolRegistry.class,
                        () ->
                                org.mockito.Mockito.mock(
                                        org.streamagent.worker.tools.ToolRegistry.class))
                .withPropertyValues(
                        "agent.examples.business.enabled=true",
                        "agent.examples.business.base-url=http://127.0.0.1:18090",
                        "agent.examples.business.service-token=fixture-token")
                .run(
                        c -> {
                            assertNotNull(c.getStartupFailure());
                            assertTrue(
                                    c.getStartupFailure()
                                            .toString()
                                            .contains(
                                                    "business examples require verified caller"
                                                            + " authentication"));
                        });
    }
}
