package org.streamagent.worker.engine;

import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Deployment-owned non-root identity shared by the Worker and its private channel consumer. */
public record EngineContainerIdentity(int uid, int gid) {
    public EngineContainerIdentity {
        if (uid < 1 || gid < 1)
            throw new IllegalArgumentException("engine container identity must be non-root");
    }

    public static EngineContainerIdentity defaults() {
        return new EngineContainerIdentity(10001, 10001);
    }

    public static EngineContainerIdentity configured(Environment env) {
        return new EngineContainerIdentity(
                env.getProperty("agent.execution.pi.container-worker-uid", Integer.class, 10001),
                env.getProperty("agent.execution.pi.container-worker-gid", Integer.class, 10001));
    }

    public void requirePlatform() {
        if (!System.getProperty("os.name").equals("Linux"))
            throw new IllegalArgumentException("Pi container execution requires a Linux Worker");
        try {
            if ((int) Files.getAttribute(Path.of("/proc/self"), "unix:uid") != uid
                    || (int) Files.getAttribute(Path.of("/proc/self"), "unix:gid") != gid)
                throw new IllegalArgumentException("Pi container identity must match the Worker");
        } catch (IOException unavailable) {
            throw new IllegalArgumentException(
                    "Pi container Worker identity unavailable", unavailable);
        }
    }

    public String dockerUser() {
        return uid + ":" + gid;
    }
}
