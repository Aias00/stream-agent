package org.streamagent.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.models")
public class ModelSettings {
    private String mode = "fake", baseUrl = "https://api.openai.com/v1", apiKey = "";
    private String chatModel = "", asrModel = "", ttsModel = "", voice = "alloy";
    private boolean ttsEnabled = false;
    public String getMode() { return mode; } public void setMode(String v) { mode = v; }
    public String getBaseUrl() { return baseUrl; } public void setBaseUrl(String v) { baseUrl = v; }
    public String getApiKey() { return apiKey; } public void setApiKey(String v) { apiKey = v; }
    public String getChatModel() { return chatModel; } public void setChatModel(String v) { chatModel = v; }
    public String getAsrModel() { return asrModel; } public void setAsrModel(String v) { asrModel = v; }
    public String getTtsModel() { return ttsModel; } public void setTtsModel(String v) { ttsModel = v; }
    public String getVoice() { return voice; } public void setVoice(String v) { voice = v; }
    public boolean isTtsEnabled() { return ttsEnabled; } public void setTtsEnabled(boolean v) { ttsEnabled = v; }
}
