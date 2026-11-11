package org.streamagent.worker.context;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

@Component
@EnabledRole("worker")
@ConfigurationProperties("agent.context.summary")
public class HistorySummarySettings {
    private boolean enabled;
    private int batchTurns = 4,
            maxInputCharacters = 6000,
            maxSummaryCharacters = 1200,
            timeoutSeconds = 5;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean value) {
        enabled = value;
    }

    public int getBatchTurns() {
        return batchTurns;
    }

    public void setBatchTurns(int value) {
        batchTurns = value;
    }

    public int getMaxInputCharacters() {
        return maxInputCharacters;
    }

    public void setMaxInputCharacters(int value) {
        maxInputCharacters = value;
    }

    public int getMaxSummaryCharacters() {
        return maxSummaryCharacters;
    }

    public void setMaxSummaryCharacters(int value) {
        maxSummaryCharacters = value;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int value) {
        timeoutSeconds = value;
    }

    @jakarta.annotation.PostConstruct
    public void validate() {
        if (batchTurns < 1
                || batchTurns > 16
                || maxInputCharacters < 1000
                || maxInputCharacters > 16000
                || maxSummaryCharacters < 128
                || maxSummaryCharacters > 4000
                || maxSummaryCharacters >= maxInputCharacters
                || timeoutSeconds < 1
                || timeoutSeconds > 30)
            throw new IllegalArgumentException("invalid history summary settings");
    }
}
