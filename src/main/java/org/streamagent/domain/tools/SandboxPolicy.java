package org.streamagent.domain.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** Immutable application sandbox authority. Images and isolation are deployment-owned. */
public record SandboxPolicy(
        String id,
        String version,
        String image,
        String runtime,
        long timeoutMs,
        int maxOutputBytes) {
    public static final String ISOLATION_VERSION = "docker-python-v1";
    public static final int MEMORY_MIB = 128, PIDS_LIMIT = 64, TMPFS_MIB = 16, UID = 65534;
    public static final String CPU_LIMIT = "0.5";
    public static final int MAX_CODE_CHARACTERS = 8192, MAX_CODE_BYTES = 16384;
    private static final ObjectMapper JSON = new ObjectMapper();

    public SandboxPolicy {
        if (id == null
                || !id.matches("[A-Za-z0-9_-]{1,64}")
                || version == null
                || !version.matches("[A-Za-z0-9_.-]{1,32}")
                || image == null
                || image.length() > 201
                || !image.matches("[A-Za-z0-9][A-Za-z0-9._/:\\-]*@sha256:[0-9a-f]{64}")
                || runtime == null
                || !runtime.matches("[A-Za-z0-9_.-]{0,64}")
                || timeoutMs < 100
                || timeoutMs > 10000
                || maxOutputBytes < 256
                || maxOutputBytes > 65536)
            throw new IllegalArgumentException("invalid application sandbox policy");
    }

    public static JsonNode inputSchema() {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "code",
                                Map.of(
                                        "type",
                                        "string",
                                        "minLength",
                                        1,
                                        "maxLength",
                                        MAX_CODE_CHARACTERS)),
                        "required",
                        java.util.List.of("code"),
                        "additionalProperties",
                        false));
    }

    public static JsonNode resultSchema(int maxOutputBytes) {
        if (maxOutputBytes < 256 || maxOutputBytes > 65536)
            throw new IllegalArgumentException("invalid sandbox output limit");
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "exit_code",
                                        Map.of("type", "integer", "minimum", 0, "maximum", 123),
                                "stdout", Map.of("type", "string", "maxLength", maxOutputBytes),
                                "isolated", Map.of("type", "boolean", "const", true)),
                        "required",
                        java.util.List.of("exit_code", "stdout", "isolated"),
                        "additionalProperties",
                        false));
    }

    /** Hash the fixed boundary too; changing it requires an explicit contract/version migration. */
    public static JsonNode isolation() {
        return JSON.valueToTree(
                Map.ofEntries(
                        Map.entry("version", ISOLATION_VERSION),
                        Map.entry("network", "none"),
                        Map.entry("read_only_root", true),
                        Map.entry("host_mounts", false),
                        Map.entry("uid", UID),
                        Map.entry("memory_mib", MEMORY_MIB),
                        Map.entry("cpu_limit", CPU_LIMIT),
                        Map.entry("pids_limit", PIDS_LIMIT),
                        Map.entry("tmpfs_mib", TMPFS_MIB),
                        Map.entry("capabilities", "NONE"),
                        Map.entry("no_new_privileges", true),
                        Map.entry("max_code_bytes", MAX_CODE_BYTES)));
    }
}
