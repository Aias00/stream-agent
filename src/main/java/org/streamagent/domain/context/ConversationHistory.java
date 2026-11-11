package org.streamagent.domain.context;

import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.List;
import java.util.Map;

/**
 * Optional bounded history strategy. Summaries are derived context, never user facts or authority.
 */
public interface ConversationHistory {
    /**
     * Requires side-effect-free replay and a run usage record before every external model request.
     */
    default boolean replaySafeBeforeModelAdmission() {
        return false;
    }

    record View(List<Models.Message> messages, Map<String, Object> provenance) {
        public View {
            messages = List.copyOf(messages);
            provenance = Map.copyOf(provenance);
        }
    }

    boolean enabled();

    View load(
            DurableStore.Run run,
            String modelMode,
            int recentTurns,
            int characterBudget,
            ExecutionContext context);
}
