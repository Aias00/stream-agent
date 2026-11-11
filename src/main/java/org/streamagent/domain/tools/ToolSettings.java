package org.streamagent.domain.tools;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties("agent.tools")
public record ToolSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("false") boolean allowWrites,
        @DefaultValue({"clock_now", "math_calculate", "knowledge_search", "memory_search"})
                List<String> allowed,
        @DefaultValue("8") int maxCalls,
        @DefaultValue("3") int maxRounds,
        @DefaultValue("20000") long budgetMs,
        @DefaultValue("8000") int maxResultCharacters,
        @DefaultValue("24000") int maxContextCharacters,
        @DefaultValue("") String mcpConfig) {
    public ToolSettings {
        allowed = List.copyOf(allowed);
        if (allowed.size() > 64
                || maxCalls < 1
                || maxCalls > 256
                || maxRounds < 1
                || maxRounds > 256
                || budgetMs < 100
                || budgetMs > 3600000
                || maxResultCharacters < 256
                || maxResultCharacters > 16000
                || maxContextCharacters < 4000
                || maxContextCharacters > 128000)
            throw new IllegalArgumentException("invalid tool limits");
    }
}
