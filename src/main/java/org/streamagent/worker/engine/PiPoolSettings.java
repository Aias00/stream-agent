package org.streamagent.worker.engine;

import org.springframework.core.env.Environment;
import java.nio.file.Path;
import java.time.Duration;

/** Deployment-only bounded configuration. No eager containers and no application overrides. */
public record PiPoolSettings(String poolId, Path root, String docker, String image, String trust,
                             int capacity, long idleMs, int maxTasks, long maxAgeMs, boolean drain) {
    public PiPoolSettings {
        if (!poolId.matches("[a-z0-9-]{1,48}") || !root.isAbsolute()
            || !root.normalize().equals(root) || root.toString().contains(",")
            || root.toString().length()>45 || !image.matches("sha256:[a-f0-9]{64}")
            || docker.isBlank() || !trust.matches("[A-Za-z0-9_-]{1,64}")
            || capacity<1 || capacity>4 || idleMs<1000 || idleMs>3600000
            || maxTasks<1 || maxTasks>1000 || maxAgeMs<1000 || maxAgeMs>86400000)
            throw new IllegalArgumentException("invalid bounded Pi pool configuration");
        // Worst-case full channel path, UTF-8 bytes, Linux sockaddr_un includes terminator.
        if ((root+"/p-"+"a".repeat(36)+"/task/channels/model.sock").getBytes(java.nio.charset.StandardCharsets.UTF_8).length>107)
            throw new IllegalArgumentException("Pi pool Unix socket path exceeds Linux limit");
    }
    public static PiPoolSettings configured(Environment e) {
        String p="agent.execution.pi.pool.";
        return new PiPoolSettings(e.getProperty(p+"id","pi-v1"),
            Path.of(e.getProperty(p+"root","/var/lib/sa-pi050151/p")),
            e.getProperty("agent.execution.pi.docker-binary","docker"),
            e.getRequiredProperty(p+"image"), e.getProperty(p+"trust","reviewed-readonly-v1"),
            e.getProperty(p+"capacity",Integer.class,1),e.getProperty(p+"idle-ms",Long.class,60000L),
            e.getProperty(p+"max-tasks",Integer.class,20),e.getProperty(p+"max-age-ms",Long.class,900000L),
            e.getProperty(p+"drain",Boolean.class,false));
    }
}
