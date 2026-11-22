package org.streamagent.worker.engine;

import org.springframework.core.env.Environment;
import org.streamagent.domain.context.TextTerms;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Independent Plan B deployment switch/resources. Legacy Pi settings are never read or changed. */
public record EngineHostPoolSettings(
        boolean enabled,
        String poolId,
        Path root,
        String docker,
        String image,
        Path integrationDirectory,
        String node,
        String bridgeScript,
        String runtimeModule,
        int maxHosts,
        int maxSlots,
        long idleMs,
        long maxAgeMs,
        int maxTasks,
        long leaseMs,
        long memoryBytes,
        int pidsLimit) {
    public EngineHostPoolSettings {
        if (!poolId.matches("[a-z0-9-]{1,48}")
                || !root.isAbsolute()
                || !root.equals(root.normalize())
                || root.toString().contains(",")
                || root.toString().contains("\0")
                || !integrationDirectory.isAbsolute()
                || !integrationDirectory.equals(integrationDirectory.normalize())
                || integrationDirectory.toString().contains(",")
                || docker.isBlank()
                || maxHosts < 1
                || maxHosts > 4
                || maxSlots < 1
                || maxSlots > 2
                || idleMs < 1000
                || idleMs > 3600000
                || maxAgeMs < 1000
                || maxAgeMs > 86400000
                || maxTasks < 1
                || maxTasks > 1000
                || leaseMs < 1000
                || leaseMs > 60000
                || memoryBytes != 1073741824L
                || pidsLimit < 16
                || pidsLimit > 128
                || !Path.of(node).isAbsolute()
                || !Path.of(bridgeScript).isAbsolute()
                || bridgeScript.contains(",")
                || !Path.of(runtimeModule).isAbsolute()
                || Path.of(bridgeScript).startsWith("/opt/engine-pool/"))
            throw new IllegalArgumentException("invalid bounded engine host pool configuration");
        if (enabled && !image.matches("sha256:[a-f0-9]{64}"))
            throw new IllegalArgumentException("engine host pool requires immutable image digest");
        socket(
                root.resolve("h-" + "a".repeat(36))
                        .resolve("tasks/1/9223372036854775807/channels/model.sock"));
    }

    public static EngineHostPoolSettings configured(Environment e) {
        String p = "agent.execution.host-pool.";
        return new EngineHostPoolSettings(
                e.getProperty(p + "enabled", Boolean.class, false),
                e.getProperty(p + "id", "engine-b-v1"),
                Path.of(e.getProperty(p + "root", "/ep")),
                e.getProperty(p + "docker-binary", "docker"),
                e.getProperty(p + "image", ""),
                Path.of(
                        e.getProperty(
                                p + "integration-directory",
                                "/opt/stream-agent/integrations/engine-pool")),
                e.getProperty(p + "node", "/usr/local/bin/node"),
                e.getProperty(p + "bridge-script", "/opt/engine-pool-bridge.mjs"),
                e.getProperty(
                        p + "runtime-module", "/opt/engines/node_modules/acpx/dist/runtime.js"),
                e.getProperty(p + "max-hosts", Integer.class, 1),
                e.getProperty(p + "max-slots", Integer.class, 2),
                e.getProperty(p + "idle-ms", Long.class, 300000L),
                e.getProperty(p + "max-age-ms", Long.class, 3600000L),
                e.getProperty(p + "max-tasks", Integer.class, 100),
                e.getProperty(p + "lease-ms", Long.class, 15000L),
                e.getProperty(p + "memory-bytes", Long.class, 1073741824L),
                e.getProperty(p + "pids-limit", Integer.class, 64));
    }

    public static void socket(Path p) {
        if (!p.isAbsolute()
                || p.toString().getBytes(StandardCharsets.UTF_8).length > 103
                || p.toString().contains("\0"))
            throw new IllegalArgumentException("engine pool Unix path exceeds 103 bytes");
    }

    public Path hostRoot(String id, long generation) {
        return root.resolve("h-" + id);
    }

    public String resourceFingerprint() {
        return TextTerms.hash(
                "PROCESS_ISOLATED|cpus=1|memory="
                        + memoryBytes
                        + "|swap="
                        + memoryBytes
                        + "|pids="
                        + pidsLimit
                        + "|tmpfs=64m|network=none|readonly|uid=995|gid=995|capdrop=ALL|no-new-privileges|init|log=none|nofile=256|code-mounts=ro2");
    }

    public String fingerprint() {
        return TextTerms.hash(
                poolId
                        + "|"
                        + root
                        + "|"
                        + image
                        + "|"
                        + integrationDirectory
                        + "|"
                        + node
                        + "|"
                        + bridgeScript
                        + "|"
                        + runtimeModule
                        + "|"
                        + maxHosts
                        + "|"
                        + maxSlots
                        + "|"
                        + idleMs
                        + "|"
                        + maxAgeMs
                        + "|"
                        + maxTasks
                        + "|"
                        + leaseMs
                        + "|"
                        + resourceFingerprint()
                        + "|protocol=1");
    }

    public void requireSupported(AcpEngineProfile p) {
        if (!p.engineId().equals("pi")
                || !p.version().equals("1.5.2")
                || !p.acpxAgent().equals(AcpEngineProfile.PI.acpxAgent())
                || p.defaultProtocol() != AcpEngineProfile.PI.defaultProtocol()
                || !p.staticContainerEnv().equals(AcpEngineProfile.PI.staticContainerEnv()))
            throw new IllegalArgumentException(
                    "host pool supports only experimental pi@1.5.2; other engines are unsupported"
                            + " pending native Linux evidence");
    }
}
