package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;

class EngineChannelMountPolicyTest {
    @TempDir Path root;

    @Test
    void relativeMountCannotReachDocker() {
        assertThrows(
                IllegalArgumentException.class,
                () -> EngineContainerLifecycle.validateChannelDirectory(Path.of("relative")));
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.WINDOWS})
    void unsupportedHostFailsClosedRatherThanUsingHostNetwork() {
        var error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> EngineContainerLifecycle.validateChannelDirectory(root));
        assertTrue(error.getMessage().contains("Linux"));
    }
}
