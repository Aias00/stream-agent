package org.streamagent.domain.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.models")
public class ModelSettings {
    private String mode = "fake", baseUrl = "https://api.openai.com/v1", apiKey = "";
    private String chatModel = "", asrModel = "", ttsModel = "", voice = "alloy";
    private String provider="openai-compatible";
    public String getProvider(){return provider;} public void setProvider(String value){provider=value;}
    private int maxInputTokens=16000,maxOutputTokens=2048,maxRunTokens=64000;
    public int getMaxInputTokens(){return maxInputTokens;} public void setMaxInputTokens(int v){maxInputTokens=v;}
    public int getMaxOutputTokens(){return maxOutputTokens;} public void setMaxOutputTokens(int v){maxOutputTokens=v;}
    public int getMaxRunTokens(){return maxRunTokens;} public void setMaxRunTokens(int v){maxRunTokens=v;}
    @jakarta.annotation.PostConstruct public void validateBudgets(){
        if(!java.util.Set.of("fake","compatible").contains(mode))throw new IllegalArgumentException("agent.models.mode must be fake or compatible");
        if(maxInputTokens<64 || maxInputTokens>1000000 || maxOutputTokens<1 || maxOutputTokens>128000 || maxRunTokens<maxOutputTokens || maxRunTokens>10000000)throw new IllegalArgumentException("invalid model token budgets");
    }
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
