package org.streamagent.domain.context;

import org.streamagent.domain.model.Models;

import java.util.List;

/** Character limits apply to the fully assembled messages; required text is never truncated. */
public final class ContextBudget {
    public static final class Exceeded extends IllegalStateException {
        public Exceeded() {
            super("context character budget exceeded");
        }
    }

    private ContextBudget() {}

    public static int requireContents(List<Models.Message> messages, int limit) {
        return require(
                messages.stream()
                        .mapToInt(
                                message ->
                                        message.content() == null
                                                ? 0
                                                : TextTerms.characters(message.content()))
                        .sum(),
                limit);
    }

    public static int requireConversation(String json, int limit) {
        return require(TextTerms.characters(json), limit);
    }

    public static int require(int characters, int limit) {
        if (characters > limit) throw new Exceeded();
        return characters;
    }
}
