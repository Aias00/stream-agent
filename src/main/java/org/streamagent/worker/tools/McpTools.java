package org.streamagent.worker.tools;

import com.fasterxml.jackson.databind.*;

import jakarta.annotation.PreDestroy;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.tools.ResultValidator;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;

import java.nio.file.*;
import java.util.*;

@Component
@EnabledRole("worker")
public class McpTools {
    private final List<McpClient> clients = new ArrayList<>();

    public McpTools(
            ToolSettings settings,
            ToolRegistry registry,
            ObjectMapper json,
            Environment env,
            ExecutionTelemetry telemetry)
            throws Exception {
        if (!settings.enabled() || settings.mcpConfig().isBlank()) return;
        Path path = Path.of(settings.mcpConfig());
        if (Files.size(path) > 131072)
            throw new IllegalArgumentException("MCP configuration too large");
        var config = json.readTree(Files.readString(path));
        var servers = config.path("servers");
        if (!servers.isArray() || servers.size() > 8)
            throw new IllegalArgumentException("invalid MCP server configuration");
        var aliases = new HashSet<String>();
        for (var server : servers) {
            String alias = server.path("name").asText();
            if (!alias.matches("[A-Za-z][A-Za-z0-9_]{0,15}") || !aliases.add(alias))
                throw new IllegalArgumentException("invalid MCP server alias");
            var allowed = new HashSet<String>();
            server.path("allowed_tools").forEach(n -> allowed.add(n.asText()));
            var readOnly = new HashSet<String>();
            server.path("read_only_tools").forEach(n -> readOnly.add(n.asText()));
            if (allowed.size() > 32 || !allowed.containsAll(readOnly))
                throw new IllegalArgumentException("invalid MCP tool policy");
            if (allowed.stream()
                    .noneMatch(name -> settings.allowed().contains(canonical(alias, name))))
                continue;
            String tokenEnv = server.path("token_env").asText(), token = "";
            if (!tokenEnv.isEmpty()) {
                if (!tokenEnv.matches("[A-Z][A-Z0-9_]{0,79}"))
                    throw new IllegalArgumentException("invalid MCP credential variable");
                token = env.getProperty(tokenEnv);
                if (token == null || token.isEmpty())
                    throw new IllegalArgumentException("MCP credential is missing");
            }
            var client =
                    new McpClient(
                            server.path("url").asText(),
                            token,
                            json,
                            server.path("call_timeout_ms").asLong(5000));
            clients.add(client);
            try (var span = telemetry.open("agent.mcp.catalog", "", Map.of("mcp.server", alias))) {
                try {
                    var found = new HashSet<String>();
                    for (var tool : client.tools(5000)) {
                        String remote = tool.path("name").asText();
                        if (!allowed.contains(remote)) continue;
                        String name = canonical(alias, remote);
                        if (!settings.allowed().contains(name)) continue;
                        found.add(remote);
                        var outputValidator =
                                tool.has("outputSchema")
                                        ? new ResultValidator(tool.get("outputSchema"))
                                        : null;
                        registry.register(
                                name,
                                tool.path("description")
                                        .asText("MCP tool")
                                        .substring(
                                                0,
                                                Math.min(
                                                        2000,
                                                        tool.path("description")
                                                                .asText("MCP tool")
                                                                .length())),
                                tool.path("inputSchema"),
                                !readOnly.contains(remote),
                                (context, args) -> {
                                    try (var call =
                                            telemetry.detached(
                                                    "agent.mcp.call",
                                                    context.traceParent(),
                                                    Map.of(
                                                            "run.id",
                                                            context.run().id(),
                                                            "session.id",
                                                            context.run().sessionId(),
                                                            "mcp.server",
                                                            alias))) {
                                        try {
                                            var result = client.call(remote, args, context);
                                            if (outputValidator != null) {
                                                if (!result.has("structuredContent"))
                                                    throw new IllegalArgumentException(
                                                            "MCP structured output required");
                                                outputValidator.validate(
                                                        result.get("structuredContent"),
                                                        json,
                                                        settings.maxResultCharacters());
                                            }
                                            return result;
                                        } catch (Exception ex) {
                                            call.error("mcp_failed");
                                            throw ex;
                                        }
                                    }
                                });
                    }
                    for (String remote : allowed)
                        if (settings.allowed().contains(canonical(alias, remote))
                                && !found.contains(remote))
                            throw new IllegalStateException("Configured MCP tool unavailable");
                } catch (Exception ex) {
                    span.error("catalog_unavailable");
                    if (server.path("required").asBoolean(true))
                        throw new IllegalStateException("Required MCP server catalog unavailable");
                }
            }
        }
    }

    static String canonical(String alias, String name) {
        String result = "mcp_" + alias + "_" + name.replaceAll("[^A-Za-z0-9_-]", "_");
        if (result.length() > 64) throw new IllegalArgumentException("MCP tool name too long");
        return result;
    }

    @PreDestroy
    public void close() {
        clients.forEach(McpClient::close);
    }
}
