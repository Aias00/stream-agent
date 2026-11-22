package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;
import org.streamagent.bootstrap.engine.EngineHostPoolConfiguration;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore.Host;
import org.streamagent.worker.engine.*;

import java.nio.file.Path;
import java.util.*;

class EngineHostPoolConfigurationTest {
    static EngineHostPoolSettings settings() {
        return EngineHostPoolSettings.configured(
                new MockEnvironment()
                        .withProperty("agent.execution.host-pool.enabled", "true")
                        .withProperty(
                                "agent.execution.host-pool.image", "sha256:" + "a".repeat(64)));
    }

    @Test
    void defaultIsOffAndDoesNotRequireDatabaseFilesystemDaemonOrEngine() {
        new ApplicationContextRunner()
                .withUserConfiguration(EngineHostPoolConfiguration.class)
                .run(
                        c -> {
                            assertNull(c.getStartupFailure());
                            assertTrue(c.getBeansOfType(EngineHostPool.class).isEmpty());
                        });
        var s = EngineHostPoolSettings.configured(new MockEnvironment());
        assertFalse(s.enabled());
        assertEquals(2, s.maxSlots());
        assertEquals(300000, s.idleMs());
        assertEquals(1073741824L, s.memoryBytes());
    }

    @Test
    void explicitDisabledSwitchStillCreatesNoRuntimeEvenWithInvalidInactivePaths() {
        new ApplicationContextRunner()
                .withUserConfiguration(EngineHostPoolConfiguration.class)
                .withPropertyValues(
                        "agent.execution.host-pool.enabled=false",
                        "agent.execution.host-pool.root=/no/such/root")
                .run(
                        c -> {
                            assertNull(c.getStartupFailure());
                            assertTrue(c.getBeansOfType(EngineHostPool.class).isEmpty());
                        });
    }

    @Test
    void enablingRequiresAcpEngineAndVersionAllowlistBeforeTouchingRuntime() {
        new ApplicationContextRunner()
                .withUserConfiguration(EngineHostPoolConfiguration.class)
                .withPropertyValues(
                        "agent.execution.host-pool.enabled=true",
                        "agent.execution.host-pool.image=sha256:" + "a".repeat(64))
                .run(
                        c -> {
                            assertNotNull(c.getStartupFailure());
                            assertTrue(
                                    rootCause(c.getStartupFailure())
                                            .getMessage()
                                            .contains("explicit ACP"));
                        });
    }

    @Test
    void legacyPoolCannotAccidentallyBeCombinedOrInheritNewResources() {
        new ApplicationContextRunner()
                .withUserConfiguration(EngineHostPoolConfiguration.class)
                .withPropertyValues(
                        "agent.execution.host-pool.enabled=true",
                        "agent.execution.host-pool.image=sha256:" + "a".repeat(64),
                        "agent.execution.acp.enabled=true",
                        "agent.execution.engines.enabled=true",
                        "agent.execution.engines.allowed=pi@1.5.2",
                        "agent.execution.pi.pool.enabled=true")
                .run(
                        c -> {
                            assertNotNull(c.getStartupFailure());
                            assertTrue(
                                    rootCause(c.getStartupFailure())
                                            .getMessage()
                                            .contains("legacy"));
                        });
        var legacy =
                EngineHostPoolSettings.configured(
                        new MockEnvironment()
                                .withProperty("agent.execution.pi.pool.capacity", "4")
                                .withProperty("agent.execution.pi.pool.idle-ms", "9999"));
        assertEquals(2, legacy.maxSlots());
        assertEquals(300000, legacy.idleMs());
    }

    @Test
    void requiresImmutableImageAndBoundedSlotsPathsAndIndependentExperimentalResourceClass() {
        for (var e :
                List.of(
                        new MockEnvironment()
                                .withProperty("agent.execution.host-pool.enabled", "true"),
                        new MockEnvironment()
                                .withProperty("agent.execution.host-pool.max-slots", "3"),
                        new MockEnvironment()
                                .withProperty(
                                        "agent.execution.host-pool.memory-bytes", "536870912"),
                        new MockEnvironment()
                                .withProperty(
                                        "agent.execution.host-pool.root", "/" + "é".repeat(26)),
                        new MockEnvironment()
                                .withProperty(
                                        "agent.execution.host-pool.bridge-script",
                                        "/opt/file,src=/unowned"),
                        new MockEnvironment()
                                .withProperty("agent.execution.host-pool.root", "/ep/../tmp")))
            assertThrows(
                    IllegalArgumentException.class, () -> EngineHostPoolSettings.configured(e));
        EngineHostPoolSettings.socket(Path.of("/" + "a".repeat(102)));
        assertThrows(
                IllegalArgumentException.class,
                () -> EngineHostPoolSettings.socket(Path.of("/" + "a".repeat(103))));
    }

    @Test
    void genericInterfaceDoesNotQualifyOtherEnginesOrPiVersions() {
        var s = settings();
        s.requireSupported(AcpEngineProfile.PI);
        for (var p : AcpEngineProfile.rolloutOrder())
            if (!p.equals(AcpEngineProfile.PI))
                assertThrows(IllegalArgumentException.class, () -> s.requireSupported(p));
        assertThrows(
                IllegalArgumentException.class,
                () -> s.requireSupported(AcpEngineProfile.PI.withVersion("1.5.3")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        s.requireSupported(
                                new AcpEngineProfile(
                                        "pi",
                                        "1.5.2",
                                        "codex",
                                        ProxyProtocol.OPENAI_CHAT,
                                        1,
                                        AcpEngineProfile.PI.staticContainerEnv())));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        s.requireSupported(
                                new AcpEngineProfile(
                                        "pi",
                                        "1.5.2",
                                        "pi",
                                        ProxyProtocol.OPENAI_CHAT,
                                        1,
                                        Map.of("UNREVIEWED", "1"))));
    }

    @Test
    void resourceVerifierRejects512MiBOomRestartHostPidExtraMountAndGenerationDrift()
            throws Exception {
        var s = settings();
        Host h =
                new Host(
                        s.poolId(),
                        0,
                        UUID.randomUUID().toString(),
                        3,
                        s.fingerprint(),
                        "a".repeat(64),
                        "owned-daemon",
                        "b".repeat(64),
                        UUID.randomUUID().toString(),
                        "READY",
                        Long.MAX_VALUE,
                        1,
                        1,
                        1);
        ObjectNode good = inspect(s, h);
        EngineHostPoolDockerRuntime.verifySpec(good, h, s, true);
        for (String mutation :
                List.of(
                        "memory",
                        "oom",
                        "restart",
                        "pid",
                        "mount",
                        "generation",
                        "rwcode",
                        "network",
                        "image",
                        "entrypoint",
                        "caps")) {
            ObjectNode copy = good.deepCopy();
            ObjectNode hc = (ObjectNode) copy.get("HostConfig");
            switch (mutation) {
                case "memory" -> hc.put("Memory", 536870912L);
                case "oom" -> ((ObjectNode) copy.get("State")).put("OOMKilled", true);
                case "restart" -> copy.put("RestartCount", 1);
                case "pid" -> hc.put("PidMode", "host");
                case "mount" ->
                        copy.withArray("Mounts")
                                .addObject()
                                .put("Destination", "/var/run/docker.sock");
                case "generation" ->
                        ((ObjectNode) copy.path("Config").path("Labels"))
                                .put("stream-agent.engine-generation", "2");
                case "rwcode" -> ((ObjectNode) copy.path("Mounts").get(1)).put("RW", true);
                case "network" -> hc.put("NetworkMode", "bridge");
                case "image" -> copy.put("Image", "sha256:" + "c".repeat(64));
                case "entrypoint" ->
                        copy.withObject("Config").putArray("Entrypoint").add("/bin/sh");
                case "caps" -> hc.withArray("CapDrop").removeAll();
            }
            assertThrows(
                    java.io.IOException.class,
                    () -> EngineHostPoolDockerRuntime.verifySpec(copy, h, s, true),
                    mutation);
        }
    }

    static ObjectNode inspect(EngineHostPoolSettings s, Host h) {
        ObjectNode v = new ObjectMapper().createObjectNode();
        v.put("Id", h.container()).put("Image", s.image()).put("RestartCount", 0);
        v.putObject("State").put("Running", true).put("OOMKilled", false);
        var c = v.putObject("Config");
        c.put("User", "995:995");
        c.putArray("Entrypoint").add(s.node());
        c.putArray("Cmd")
                .add("/opt/engine-pool/entrypoint.mjs")
                .add(s.hostRoot(h.id(), h.generation()).toString());
        var l = c.putObject("Labels");
        Map.of(
                        "stream-agent.engine-pool",
                        h.poolId(),
                        "stream-agent.engine-host",
                        h.id(),
                        "stream-agent.engine-generation",
                        Long.toString(h.generation()),
                        "stream-agent.engine-partition",
                        h.partition(),
                        "stream-agent.engine-config",
                        h.configHash(),
                        "stream-agent.engine-daemon",
                        TextTerms.hash(h.daemon()))
                .forEach(l::put);
        var hc = v.putObject("HostConfig");
        hc.put("ReadonlyRootfs", true)
                .put("Init", true)
                .put("NetworkMode", "none")
                .put("PidMode", "")
                .put("IpcMode", "private")
                .put("Privileged", false)
                .put("Memory", s.memoryBytes())
                .put("MemorySwap", s.memoryBytes())
                .put("NanoCpus", 1000000000L)
                .put("PidsLimit", s.pidsLimit());
        hc.putObject("LogConfig").put("Type", "none");
        hc.putObject("RestartPolicy").put("Name", "no");
        hc.putArray("CapDrop").add("ALL");
        hc.putArray("Ulimits").addObject().put("Name", "nofile").put("Soft", 256).put("Hard", 256);
        hc.putArray("SecurityOpt").add("no-new-privileges:true");
        hc.putObject("Tmpfs").put("/tmp", "rw,nosuid,nodev,noexec,size=64m,mode=1777");
        var m = v.putArray("Mounts");
        m.addObject()
                .put("Type", "bind")
                .put("Propagation", "rprivate")
                .put("RW", true)
                .put("Source", s.hostRoot(h.id(), h.generation()).toString())
                .put("Destination", s.hostRoot(h.id(), h.generation()).toString());
        m.addObject()
                .put("Type", "bind")
                .put("Propagation", "rprivate")
                .put("RW", false)
                .put("Source", s.integrationDirectory().toString())
                .put("Destination", "/opt/engine-pool");
        m.addObject()
                .put("Type", "bind")
                .put("Propagation", "rprivate")
                .put("RW", false)
                .put(
                        "Source",
                        s.integrationDirectory()
                                .getParent()
                                .resolve("engines/acpx-container-bridge.mjs")
                                .toString())
                .put("Destination", s.bridgeScript());
        return v;
    }

    static Throwable rootCause(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t;
    }
}
