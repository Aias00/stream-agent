package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.tools.ToolSettings;

import java.util.List;

class ToolTimeoutPolicyTest {
    ToolEngine engine(MockEnvironment environment) {
        var settings =
                new ToolSettings(
                        true, false, List.of("mcp_collect"), 8, 3, 600000, 8000, 24000, "");
        var engine = new ToolEngine(null, null, settings, null, null);
        ReflectionTestUtils.setField(engine, "environment", environment);
        return engine;
    }

    @Test
    void longOverrideIsValidatedAtStartup() {
        assertDoesNotThrow(
                () ->
                        engine(
                                        new MockEnvironment()
                                                .withProperty(
                                                        "agent.tools.timeouts.mcp_collect.timeout-ms",
                                                        "540000"))
                                .validateRetry());
        assertDoesNotThrow(
                () ->
                        engine(
                                        new MockEnvironment()
                                                .withProperty(
                                                        "agent.tools.timeouts.mcp_collect.timeout-ms",
                                                        "600000"))
                                .validateRetry());
    }

    @Test
    void invalidOverridesFailBeforeAcceptingBusinessTraffic() {
        for (String value : List.of("0", "600001"))
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            engine(
                                            new MockEnvironment()
                                                    .withProperty(
                                                            "agent.tools.timeouts.mcp_collect.timeout-ms",
                                                            value))
                                    .validateRetry());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        engine(
                                        new MockEnvironment()
                                                .withProperty(
                                                        "agent.tools.timeouts.mcp_collect.max-retries",
                                                        "6"))
                                .validateRetry());
        assertThrows(
                org.springframework.core.convert.ConversionFailedException.class,
                () ->
                        engine(
                                        new MockEnvironment()
                                                .withProperty(
                                                        "agent.tools.timeouts.mcp_collect.timeout-ms",
                                                        "not-a-number"))
                                .validateRetry());
    }
}
