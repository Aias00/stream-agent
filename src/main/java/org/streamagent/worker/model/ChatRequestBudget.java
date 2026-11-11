package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared request shape and conservative UTF-8 estimate; constructing it never reserves or sends.
 */
public final class ChatRequestBudget {
    private ChatRequestBudget() {}

    /** Resolve on the owning worker, matching RoutingModels before any reactive callbacks. */
    public static ModelSettings selectedSettings(ModelSettings deployment) {
        var selection = ExecutionSelection.current();
        return selection == null || selection.model() == null
                ? deployment
                : deployment.forBinding(selection.model());
    }

    public static int maxInput(ModelSettings settings) {
        var policy = AgentConfiguration.current();
        return policy == null
                ? settings.getMaxInputTokens()
                : Math.min(settings.getMaxInputTokens(), policy.maxInputTokens());
    }

    public static int maxOutput(ModelSettings settings) {
        var policy = AgentConfiguration.current();
        return policy == null
                ? settings.getMaxOutputTokens()
                : Math.min(settings.getMaxOutputTokens(), policy.maxOutputTokens());
    }

    /** Settings must already represent the selected route, as they do in CompatibleModels. */
    public static Map<String, Object> body(
            ModelSettings settings, List<Models.Message> messages, List<Models.ToolSpec> tools) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", settings.getChatModel());
        body.put("stream", true);
        body.put("messages", messages);
        // Anthropic requires a protocol-level maximum. Other routes use provider defaults in
        // observation mode.
        if (ModelBudget.enforcesTokenBudget() || settings.getProtocol().equals("anthropic"))
            body.put("max_completion_tokens", maxOutput(settings));
        body.put("stream_options", Map.of("include_usage", true));
        if (!tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
            body.put("parallel_tool_calls", false);
        }
        return body;
    }

    /** UTF-8 bytes plus explicit framing allowance; this is not provider billing tokenization. */
    public static int estimate(
            ObjectMapper mapper, Map<String, Object> body, int messageCount, int toolCount) {
        if (messageCount < 0 || toolCount < 0)
            throw new IllegalArgumentException("invalid model request counts");
        try {
            return Math.addExact(
                    mapper.writeValueAsBytes(body).length,
                    Math.multiplyExact(Math.addExact(messageCount, toolCount), 32));
        } catch (Exception failure) {
            throw new IllegalArgumentException("model input cannot be estimated", failure);
        }
    }

    /**
     * Preflight optional inputs using the actual binding's model name and effective policy limits.
     */
    public static boolean fitsCurrent(
            ModelSettings deployment,
            ObjectMapper mapper,
            List<Models.Message> messages,
            List<Models.ToolSpec> tools) {
        var selected = selectedSettings(deployment);
        return !ModelBudget.enforcesTokenBudget()
                || estimate(mapper, body(selected, messages, tools), messages.size(), tools.size())
                        <= maxInput(selected);
    }
}
