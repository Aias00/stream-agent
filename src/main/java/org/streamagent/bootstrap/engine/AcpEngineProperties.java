package org.streamagent.bootstrap.engine;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Files;
import java.nio.file.Path;

@ConfigurationProperties("agent.execution.acp")
public class AcpEngineProperties {
    private boolean enabled;
    private String profile = "pi";
    private String version = "";
    private int poolRevision = 1;
    private String node = "node";
    private String bridgeScript = "";
    private String runtimeModule = "";
    private String socketPath = "";
    private String workingRoot = "";
    private boolean toolsEnabled = true;
    private long startupTimeoutMs = 10_000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getProfile() {
        return profile;
    }

    public void setProfile(String profile) {
        this.profile = profile;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public int getPoolRevision() {
        return poolRevision;
    }

    public void setPoolRevision(int poolRevision) {
        this.poolRevision = poolRevision;
    }

    public String getNode() {
        return node;
    }

    public void setNode(String node) {
        this.node = node;
    }

    public String getBridgeScript() {
        return bridgeScript;
    }

    public void setBridgeScript(String bridgeScript) {
        this.bridgeScript = bridgeScript;
    }

    public String getRuntimeModule() {
        return runtimeModule;
    }

    public void setRuntimeModule(String runtimeModule) {
        this.runtimeModule = runtimeModule;
    }

    public String getSocketPath() {
        return socketPath;
    }

    public void setSocketPath(String socketPath) {
        this.socketPath = socketPath;
    }

    public String getWorkingRoot() {
        return workingRoot;
    }

    public void setWorkingRoot(String workingRoot) {
        this.workingRoot = workingRoot;
    }

    public boolean isToolsEnabled() {
        return toolsEnabled;
    }

    public void setToolsEnabled(boolean toolsEnabled) {
        this.toolsEnabled = toolsEnabled;
    }

    public long getStartupTimeoutMs() {
        return startupTimeoutMs;
    }

    public void setStartupTimeoutMs(long startupTimeoutMs) {
        this.startupTimeoutMs = startupTimeoutMs;
    }

    public void validate() {
        validate(false);
    }

    public void validate(boolean pooled) {
        if (workingRoot == null || workingRoot.isBlank() || !Path.of(workingRoot).isAbsolute())
            throw new IllegalArgumentException("ACP workingRoot must be an absolute path");
        if (startupTimeoutMs < 50 || startupTimeoutMs > 60_000)
            throw new IllegalArgumentException("ACP startupTimeoutMs must be within 50..60000 ms");
        if (poolRevision < 1 || poolRevision > 9999)
            throw new IllegalArgumentException("ACP poolRevision must be within 1..9999");
        boolean hasSocket = socketPath != null && !socketPath.isBlank();
        boolean hasBridge = bridgeScript != null && !bridgeScript.isBlank();
        if (pooled) return;
        if (!hasSocket && !hasBridge)
            throw new IllegalArgumentException(
                    "ACP engine requires either socketPath or bridgeScript");
        if (hasSocket && !Path.of(socketPath).isAbsolute())
            throw new IllegalArgumentException("ACP socketPath must be an absolute path");
        if (hasBridge) {
            Path script = Path.of(bridgeScript);
            if (!script.isAbsolute() || !Files.isRegularFile(script))
                throw new IllegalArgumentException(
                        "ACP bridgeScript must be an existing absolute file");
        }
    }
}
