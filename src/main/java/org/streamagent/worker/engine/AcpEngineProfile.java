package org.streamagent.worker.engine;

import org.streamagent.domain.execution.AgentRuntime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Version-pinned deployment profile for an ACP CLI engine managed via acpx.
 *
 * <p>Defines pool partition naming ({@code {engineId}-resident-acp-v{rev}}), protocol defaults, and
 * container-side environment variables that point solely at the host {@link RunModelProxy} and
 * disable CLI background helper traffic (title generation, auto-summary, telemetry, updates).
 */
public record AcpEngineProfile(
        String engineId,
        String version,
        String acpxAgent,
        ProxyProtocol defaultProtocol,
        int poolRevision,
        Map<String, String> staticContainerEnv) {

    private static final Set<String> ENGINE_FEATURES =
            Set.of("streaming", "cancellation", "structured_result", "tool_calling");

    public static final AcpEngineProfile PI =
            new AcpEngineProfile(
                    "pi",
                    "1.5.2",
                    "pi",
                    ProxyProtocol.OPENAI_CHAT,
                    1,
                    Map.of(
                            "PI_OFFLINE", "1",
                            "NO_UPDATE_NOTIFIER", "1",
                            "DISABLE_TELEMETRY", "1"));

    public static final AcpEngineProfile OPENCODE =
            new AcpEngineProfile(
                    "opencode",
                    "1",
                    "opencode",
                    ProxyProtocol.OPENAI_CHAT,
                    1,
                    Map.of(
                            "OPENCODE_DISABLE_AUTOUPDATE", "1",
                            "OPENCODE_DISABLE_LSP_DOWNLOAD", "1",
                            "OPENCODE_DISABLE_TITLE_GENERATION", "1",
                            "NO_UPDATE_NOTIFIER", "1",
                            "DISABLE_TELEMETRY", "1"));

    public static final AcpEngineProfile CODEX =
            new AcpEngineProfile(
                    "codex",
                    "1",
                    "codex",
                    ProxyProtocol.OPENAI_RESPONSES,
                    1,
                    Map.of(
                            "CODEX_DISABLE_TELEMETRY", "1",
                            "CODEX_DISABLE_UPDATE_CHECK", "1",
                            "NO_UPDATE_NOTIFIER", "1",
                            "DISABLE_TELEMETRY", "1"));

    public static final AcpEngineProfile CLAUDE_CODE =
            new AcpEngineProfile(
                    "claude-code",
                    "1",
                    "claude",
                    ProxyProtocol.ANTHROPIC_MESSAGES,
                    1,
                    Map.of(
                            "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1",
                            "DISABLE_AUTOUPDATER", "1",
                            "DISABLE_TELEMETRY", "1",
                            "DISABLE_ERROR_REPORTING", "1",
                            "NO_UPDATE_NOTIFIER", "1"));

    public static final AcpEngineProfile GEMINI_CLI =
            new AcpEngineProfile(
                    "gemini-cli",
                    "1",
                    "gemini",
                    ProxyProtocol.GEMINI_GENERATE,
                    1,
                    Map.of(
                            "GEMINI_TELEMETRY_ENABLED", "false",
                            "GEMINI_CLI_DISABLE_AUTO_MEMORY", "1",
                            "NO_UPDATE_NOTIFIER", "1",
                            "DISABLE_TELEMETRY", "1"));

    private static final List<AcpEngineProfile> ROLLOUT_ORDER =
            List.of(PI, OPENCODE, CODEX, CLAUDE_CODE, GEMINI_CLI);

    public AcpEngineProfile {
        if (engineId == null || !engineId.matches("[a-z][a-z0-9_.-]{0,63}"))
            throw new IllegalArgumentException("invalid ACP engine id");
        if (version == null || !version.matches("[A-Za-z0-9_.-]{1,32}"))
            throw new IllegalArgumentException("invalid ACP engine version");
        if (acpxAgent == null || !acpxAgent.matches("[a-z][a-z0-9_-]{0,63}"))
            throw new IllegalArgumentException("invalid acpx agent name");
        Objects.requireNonNull(defaultProtocol, "defaultProtocol");
        if (poolRevision < 1 || poolRevision > 9999)
            throw new IllegalArgumentException("invalid pool revision");
        staticContainerEnv =
                staticContainerEnv == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(staticContainerEnv));
    }

    public static List<AcpEngineProfile> rolloutOrder() {
        return ROLLOUT_ORDER;
    }

    public static AcpEngineProfile builtin(String engineId) {
        if (engineId == null || engineId.isBlank())
            throw new IllegalArgumentException("engineId is required");
        String normalized = engineId.trim().toLowerCase(java.util.Locale.ROOT);
        for (var profile : ROLLOUT_ORDER) {
            if (profile.engineId().equals(normalized) || profile.acpxAgent().equals(normalized))
                return profile;
        }
        throw new IllegalArgumentException("unsupported ACP engine profile: " + engineId);
    }

    public AcpEngineProfile withVersion(String pinnedVersion) {
        return new AcpEngineProfile(
                engineId,
                pinnedVersion,
                acpxAgent,
                defaultProtocol,
                poolRevision,
                staticContainerEnv);
    }

    public AcpEngineProfile withPoolRevision(int revision) {
        return new AcpEngineProfile(
                engineId, version, acpxAgent, defaultProtocol, revision, staticContainerEnv);
    }

    public String key() {
        return engineId + "@" + version;
    }

    /** Standardized resident pool partition name: {@code {engineId}-resident-acp-v{rev}}. */
    public String poolPartition() {
        return engineId + "-resident-acp-v" + poolRevision;
    }

    public AgentRuntime.Descriptor descriptor() {
        return new AgentRuntime.Descriptor(engineId, version, ENGINE_FEATURES);
    }

    /**
     * Builds the explicit, minimal child process environment for one run. Contains ONLY the
     * single-run host proxy endpoint/token and helper-disabling flags — never upstream credentials.
     */
    public Map<String, String> buildContainerEnv(RunModelProxy.Grant grant, String model) {
        Objects.requireNonNull(grant, "grant");
        if (model == null || model.isBlank())
            throw new IllegalArgumentException("model is required");
        var env = new LinkedHashMap<>(staticContainerEnv);
        env.put("STREAMAGENT_MODEL", model);
        String baseUrl = grant.baseUrl();
        String token = grant.token();
        switch (grant.protocol()) {
            case OPENAI_CHAT, OPENAI_RESPONSES -> {
                env.put("OPENAI_BASE_URL", baseUrl);
                env.put("OPENAI_API_KEY", token);
            }
            case ANTHROPIC_MESSAGES -> {
                env.put("ANTHROPIC_BASE_URL", baseUrl);
                env.put("ANTHROPIC_API_KEY", token);
            }
            case GEMINI_GENERATE -> {
                env.put("GEMINI_BASE_URL", baseUrl);
                env.put("GOOGLE_GEMINI_BASE_URL", baseUrl);
                env.put("GEMINI_API_KEY", token);
            }
        }
        return Collections.unmodifiableMap(env);
    }
}
