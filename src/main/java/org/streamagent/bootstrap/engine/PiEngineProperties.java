package org.streamagent.bootstrap.engine;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.*;

/** Operator-owned local trial configuration; no commands, endpoints or credentials from callers. */
@ConfigurationProperties(prefix = "agent.execution.pi")
public class PiEngineProperties {
    private boolean enabled, localTrialsEnabled, resourceToolsEnabled;
    private String node = "", cli = "", workingRoot = "";
    private long startupTimeoutMs = 5000;
    private int maxRecordBytes = 1024 * 1024;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean v) {
        enabled = v;
    }

    public boolean isLocalTrialsEnabled() {
        return localTrialsEnabled;
    }

    public void setLocalTrialsEnabled(boolean v) {
        localTrialsEnabled = v;
    }

    public boolean isResourceToolsEnabled() {
        return resourceToolsEnabled;
    }

    public void setResourceToolsEnabled(boolean v) {
        resourceToolsEnabled = v;
    }

    public String getNode() {
        return node;
    }

    public void setNode(String v) {
        node = v;
    }

    public String getCli() {
        return cli;
    }

    public void setCli(String v) {
        cli = v;
    }

    public String getWorkingRoot() {
        return workingRoot;
    }

    public void setWorkingRoot(String v) {
        workingRoot = v;
    }

    public long getStartupTimeoutMs() {
        return startupTimeoutMs;
    }

    public void setStartupTimeoutMs(long v) {
        startupTimeoutMs = v;
    }

    public int getMaxRecordBytes() {
        return maxRecordBytes;
    }

    public void setMaxRecordBytes(int v) {
        maxRecordBytes = v;
    }

    public void validate() {
        if (!localTrialsEnabled)
            throw new IllegalArgumentException(
                    "Pi requires explicit local trial opt-in; production isolation is not"
                            + " implemented");
        for (String path : new String[] {node, cli, workingRoot})
            if (path == null || path.isBlank() || !Path.of(path).isAbsolute())
                throw new IllegalArgumentException("Pi deployment paths must be absolute");
        if (!Files.isRegularFile(Path.of(node))
                || !Files.isExecutable(Path.of(node))
                || !Files.isRegularFile(Path.of(cli)))
            throw new IllegalArgumentException("Pi runtime files unavailable");
        if (startupTimeoutMs < 50
                || startupTimeoutMs > 60000
                || maxRecordBytes < 1024
                || maxRecordBytes > 4 * 1024 * 1024)
            throw new IllegalArgumentException("invalid Pi deployment limits");
    }
}
