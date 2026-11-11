package org.streamagent.domain.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.models")
public class ModelSettings {
    private int chatFirstSeconds = 60, chatIdleSeconds = 60;

    public int getChatFirstSeconds() {
        return chatFirstSeconds;
    }

    public int getChatIdleSeconds() {
        return chatIdleSeconds;
    }

    public void setChatFirstSeconds(int value) {
        if (value < 1 || value > 600)
            throw new IllegalArgumentException("invalid chat first timeout");
        chatFirstSeconds = value;
    }

    public void setChatIdleSeconds(int value) {
        if (value < 1 || value > 600)
            throw new IllegalArgumentException("invalid chat idle timeout");
        chatIdleSeconds = value;
    }

    private int maxToolProposals = 64;

    public int getMaxToolProposals() {
        return maxToolProposals;
    }

    public void setMaxToolProposals(int value) {
        if (value < 1 || value > 256)
            throw new IllegalArgumentException("invalid tool proposal limit");
        maxToolProposals = value;
    }

    /**
     * Named routes are provisioned by operators; management APIs never accept endpoints or secrets.
     */
    public static class Route {
        private String structuredOutput = "prompt";

        public String getStructuredOutput() {
            return structuredOutput;
        }

        public void setStructuredOutput(String value) {
            validateStructuredOutput(value);
            structuredOutput = value;
        }

        private String model = "";

        /** Default inference model for bindings that select only this Provider. */
        public String getModel() {
            return model;
        }

        public void setModel(String value) {
            model = value;
        }

        private String baseUrl = "",
                apiKey = "",
                provider = "openai-compatible",
                protocol = "openai-chat",
                providerProfile = "none",
                capacityBucket = "default";
        private boolean enabled = true;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String value) {
            baseUrl = value;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String value) {
            apiKey = value;
        }

        public String getProvider() {
            return provider;
        }

        public void setProvider(String value) {
            provider = value;
        }

        public String getProtocol() {
            return protocol;
        }

        public void setProtocol(String value) {
            protocol = value;
        }

        public String getProviderProfile() {
            return providerProfile;
        }

        public void setProviderProfile(String value) {
            providerProfile = value;
        }

        public String getCapacityBucket() {
            return capacityBucket;
        }

        public void setCapacityBucket(String value) {
            capacityBucket = value;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean value) {
            enabled = value;
        }
    }

    private java.util.Map<String, Route> routes = new java.util.LinkedHashMap<>();

    public java.util.Map<String, Route> getRoutes() {
        return routes;
    }

    public void setRoutes(java.util.Map<String, Route> value) {
        routes = value;
    }

    public java.util.List<String> routeNames() {
        var names = new java.util.TreeSet<String>();
        names.add("default");
        routes.forEach(
                (id, route) -> {
                    if (route.isEnabled()) names.add(id);
                });
        return java.util.List.copyOf(names);
    }

    /**
     * Safe control-plane metadata: IDs, protocol and default model only; never endpoints or
     * credentials.
     */
    public record Provider(
            String id, String provider, String protocol, boolean enabled, String defaultModel) {}

    public java.util.List<Provider> providers() {
        var result = new java.util.ArrayList<Provider>();
        result.add(new Provider("default", provider, protocol, true, chatModel));
        routes.entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .forEach(
                        entry -> {
                            var route = entry.getValue();
                            result.add(
                                    new Provider(
                                            entry.getKey(),
                                            route.getProvider(),
                                            route.getProtocol(),
                                            route.isEnabled(),
                                            route.getModel()));
                        });
        return java.util.List.copyOf(result);
    }

    public Provider requireProvider(String id) {
        return providers().stream()
                .filter(value -> value.id().equals(id) && value.enabled())
                .findFirst()
                .orElseThrow(
                        () ->
                                new IllegalArgumentException(
                                        "provider is not configured or enabled"));
    }

    public ModelSettings forBinding(ExecutionSelection.ModelBinding binding) {
        var result = new ModelSettings();
        result.maxToolProposals = maxToolProposals;
        result.chatFirstSeconds = chatFirstSeconds;
        result.chatIdleSeconds = chatIdleSeconds;
        result.setMode("compatible");
        result.setChatModel(binding.model());
        result.routeId = binding.route();
        if (binding.route().equals("default")) {
            if (!"compatible".equals(mode))
                throw new IllegalStateException("model route unavailable");
            result.setBaseUrl(baseUrl);
            result.setApiKey(apiKey);
            result.setProvider(provider);
            result.setStructuredOutput(structuredOutput);
            result.setProtocol(protocol);
            result.setProviderProfile(providerProfile);
            result.setCapacityBucket(capacityBucket);
        } else {
            var route = routes.get(binding.route());
            if (route == null
                    || !route.isEnabled()
                    || route.getBaseUrl() == null
                    || route.getBaseUrl().isBlank())
                throw new IllegalStateException("model route unavailable");
            result.setBaseUrl(route.getBaseUrl());
            result.setApiKey(route.getApiKey());
            result.setProvider(route.getProvider());
            result.setStructuredOutput(route.getStructuredOutput());
            result.setProtocol(route.getProtocol());
            result.setProviderProfile(route.getProviderProfile());
            result.setCapacityBucket(route.getCapacityBucket());
        }
        result.setMaxInputTokens(maxInputTokens);
        result.setMaxOutputTokens(maxOutputTokens);
        result.setMaxRunTokens(maxRunTokens);
        result.setMaxSseEventBytes(maxSseEventBytes);
        result.setMaxStreamBytes(maxStreamBytes);
        result.setMaxStreamEvents(maxStreamEvents);
        // Gateway metadata may omit endpoints. Resolving an execution binding may not:
        // this pure check is also used before a Worker consumes the task's lease/epoch.
        result.validateBudgets();
        validateEndpoint(result.getBaseUrl());
        return result;
    }

    private String structuredOutput = "prompt";

    public String getStructuredOutput() {
        return structuredOutput;
    }

    public void setStructuredOutput(String value) {
        validateStructuredOutput(value);
        structuredOutput = value;
    }

    private static void validateStructuredOutput(String value) {
        if (!java.util.Set.of("prompt", "json_object", "json_schema").contains(value))
            throw new IllegalArgumentException("invalid structured output mode");
    }

    private static void validateStructuredOutputProtocol(
            String mode, String protocol, String profile) {
        if (!"prompt".equals(mode) && (!"openai-chat".equals(protocol) || !"none".equals(profile)))
            throw new IllegalArgumentException(
                    "structured output requires a declared direct openai-chat route");
    }

    private String mode = "fake", baseUrl = "https://api.openai.com/v1", apiKey = "";
    private String chatModel = "", asrModel = "", ttsModel = "", voice = "alloy";
    private String provider = "openai-compatible",
            protocol = "openai-chat",
            providerProfile = "none";
    private String routeId = "default", capacityBucket = "default";

    /**
     * Runtime identity is selected from a published binding, never accepted from caller
     * configuration.
     */
    public String getRouteId() {
        return routeId;
    }

    public String getCapacityBucket() {
        return capacityBucket;
    }

    public void setCapacityBucket(String value) {
        capacityBucket = value;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String value) {
        provider = value;
    }

    public String getProtocol() {
        return protocol;
    }

    public void setProtocol(String value) {
        protocol = value;
    }

    public String getProviderProfile() {
        return providerProfile;
    }

    public void setProviderProfile(String value) {
        providerProfile = value;
    }

    private int maxInputTokens = 16000, maxOutputTokens = 2048, maxRunTokens = 64000;
    private int maxSseEventBytes = 262144, maxStreamBytes = 4194304, maxStreamEvents = 8192;

    public int getMaxSseEventBytes() {
        return maxSseEventBytes;
    }

    public void setMaxSseEventBytes(int value) {
        maxSseEventBytes = value;
    }

    public int getMaxStreamBytes() {
        return maxStreamBytes;
    }

    public void setMaxStreamBytes(int value) {
        maxStreamBytes = value;
    }

    public int getMaxStreamEvents() {
        return maxStreamEvents;
    }

    public void setMaxStreamEvents(int value) {
        maxStreamEvents = value;
    }

    public void validateStreaming() {
        if (maxSseEventBytes < 16384 || maxSseEventBytes > 1048576)
            throw new IllegalArgumentException(
                    "agent.models.max-sse-event-bytes must be between 16384 and 1048576");
        if (maxStreamBytes < 16384 || maxStreamBytes > 67108864)
            throw new IllegalArgumentException(
                    "agent.models.max-stream-bytes must be between 16384 and 67108864");
        if (maxStreamEvents < 16 || maxStreamEvents > 65536)
            throw new IllegalArgumentException(
                    "agent.models.max-stream-events must be between 16 and 65536");
        validateProtocol(protocol, providerProfile);
        validateStructuredOutputProtocol(structuredOutput, protocol, providerProfile);
    }

    private static void validateProtocol(String protocol, String profile) {
        if (protocol == null
                || !java.util.Set.of("openai-chat", "openai-responses", "anthropic", "gemini")
                        .contains(protocol))
            throw new IllegalArgumentException("unsupported model protocol");
        if (profile == null || !java.util.Set.of("none", "deepseek-chat").contains(profile))
            throw new IllegalArgumentException("unsupported model provider profile");
        if (profile.equals("deepseek-chat") && !protocol.equals("openai-chat"))
            throw new IllegalArgumentException("deepseek-chat requires openai-chat protocol");
    }

    public int getMaxInputTokens() {
        return maxInputTokens;
    }

    public void setMaxInputTokens(int v) {
        maxInputTokens = v;
    }

    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(int v) {
        maxOutputTokens = v;
    }

    public int getMaxRunTokens() {
        return maxRunTokens;
    }

    public void setMaxRunTokens(int v) {
        maxRunTokens = v;
    }

    @jakarta.annotation.PostConstruct
    public void validateBudgets() {
        validateStreaming();
        validateCapacityBucket(capacityBucket);
        if (!java.util.Set.of("fake", "compatible").contains(mode))
            throw new IllegalArgumentException("agent.models.mode must be fake or compatible");
        if (maxInputTokens < 64
                || maxInputTokens > 1000000
                || maxOutputTokens < 1
                || maxOutputTokens > 128000
                || maxRunTokens < maxOutputTokens
                || maxRunTokens > 10000000)
            throw new IllegalArgumentException("invalid model token budgets");
        if (routes == null || routes.size() > 32)
            throw new IllegalArgumentException("invalid model routes");
        routes.forEach(
                (id, route) -> {
                    if (id == null
                            || !id.matches("[A-Za-z0-9_-]{1,64}")
                            || id.equals("default")
                            || route == null)
                        throw new IllegalArgumentException("invalid model route");
                    if (route.getModel() != null
                            && !route.getModel().isBlank()
                            && !route.getModel().matches("[A-Za-z0-9][A-Za-z0-9_./:@+\\-]{0,199}"))
                        throw new IllegalArgumentException("invalid provider default model");
                    validateProtocol(route.getProtocol(), route.getProviderProfile());
                    validateStructuredOutputProtocol(
                            route.getStructuredOutput(),
                            route.getProtocol(),
                            route.getProviderProfile());
                    validateCapacityBucket(route.getCapacityBucket());
                    if (route.getBaseUrl() != null && !route.getBaseUrl().isBlank())
                        validateEndpoint(route.getBaseUrl());
                });
    }

    private static void validateEndpoint(String value) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("invalid model route endpoint");
        var uri = java.net.URI.create(value);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null)
            throw new IllegalArgumentException("invalid model route endpoint");
    }

    private static void validateCapacityBucket(String value) {
        if (value == null || !value.matches("[a-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid model capacity bucket");
    }

    private int speechFirstSeconds = 15, speechIdleSeconds = 15, speechTotalSeconds = 20;

    public int getSpeechFirstSeconds() {
        return speechFirstSeconds;
    }

    public int getSpeechIdleSeconds() {
        return speechIdleSeconds;
    }

    public int getSpeechTotalSeconds() {
        return speechTotalSeconds;
    }

    public void setSpeechTimeouts(int first, int idle, int total) {
        speechFirstSeconds = first;
        speechIdleSeconds = idle;
        speechTotalSeconds = total;
    }

    private boolean speechSpeedConfigured;

    public boolean isSpeechSpeedConfigured() {
        return speechSpeedConfigured;
    }

    private double speechSpeed = 1;

    public double getSpeechSpeed() {
        return speechSpeed;
    }

    public void setSpeechSpeed(double value) {
        if (!Double.isFinite(value) || value < 0.25 || value > 4)
            throw new IllegalArgumentException("invalid speech speed");
        speechSpeed = value;
        speechSpeedConfigured = true;
    }

    private boolean ttsEnabled = false;

    public String getMode() {
        return mode;
    }

    public void setMode(String v) {
        mode = v;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String v) {
        baseUrl = v;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String v) {
        apiKey = v;
    }

    public String getChatModel() {
        return chatModel;
    }

    public void setChatModel(String v) {
        chatModel = v;
    }

    public String getAsrModel() {
        return asrModel;
    }

    public void setAsrModel(String v) {
        asrModel = v;
    }

    public String getTtsModel() {
        return ttsModel;
    }

    public void setTtsModel(String v) {
        ttsModel = v;
    }

    public String getVoice() {
        return voice;
    }

    public void setVoice(String v) {
        voice = v;
    }

    public boolean isTtsEnabled() {
        return ttsEnabled;
    }

    public void setTtsEnabled(boolean v) {
        ttsEnabled = v;
    }
}
