package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class EngineContainerIdentityTest {
    @Test
    void deploymentIdentityDefaultsRemainCompatibleAndRootIsRejected() {
        assertEquals(
                "10001:10001",
                EngineContainerIdentity.configured(new MockEnvironment()).dockerUser());
        assertThrows(IllegalArgumentException.class, () -> new EngineContainerIdentity(0, 995));
        assertThrows(IllegalArgumentException.class, () -> new EngineContainerIdentity(995, 0));
        assertThrows(IllegalArgumentException.class, () -> new EngineContainerIdentity(-1, 995));
    }

    @Test
    void hostServiceIdentityIsExplicitAndMustMatchActualWorker() {
        var identity =
                EngineContainerIdentity.configured(
                        new MockEnvironment()
                                .withProperty("agent.execution.pi.container-worker-uid", "995")
                                .withProperty("agent.execution.pi.container-worker-gid", "995"));
        assertEquals("995:995", identity.dockerUser());
        // This deliberately impossible identity must fail before accessing Docker.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new EngineContainerIdentity(Integer.MAX_VALUE, Integer.MAX_VALUE)
                                .requirePlatform());
    }
}
