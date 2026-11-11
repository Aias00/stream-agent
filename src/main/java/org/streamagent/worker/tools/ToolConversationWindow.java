package org.streamagent.worker.tools;

import org.streamagent.domain.context.ContextBudget;
import org.streamagent.domain.model.Models;

import java.util.*;
import java.util.function.Function;

/**
 * Keeps original instructions, call pairing, recent observations and public notes. Full tool
 * results remain in the durable tool ledger and can be read again via tools.
 */
final class ToolConversationWindow {
    private ToolConversationWindow() {}

    private static String archive(String content) {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var out = json.createObjectNode();
        out.put("archived_observation", true);
        out.put(
                "instruction",
                "Page already delivered. Continue from ENGINE_READ_PROGRESS next_unread_offset;"
                        + " re-read only for targeted verification. Full observation remains in"
                        + " execution ledger.");
        try {
            var value = json.readTree(content).path("value");
            var metadata = out.putObject("page");
            for (String field :
                    List.of(
                            "resource_id",
                            "base_resource_id",
                            "path",
                            "sha256",
                            "offset",
                            "next_offset",
                            "total_characters",
                            "has_more",
                            "start_line",
                            "end_line")) {
                var node = value.get(field);
                if (node != null && node.isValueNode() && node.toString().length() <= 1024)
                    metadata.set(field, node);
            }
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    static void fit(List<Models.Message> messages, int limit, Function<Object, String> encode) {
        fit(messages, limit, encode, ignored -> true);
    }

    private static void require(
            List<Models.Message> messages,
            int limit,
            Function<Object, String> encode,
            java.util.function.Predicate<List<Models.Message>> inputFits) {
        ContextBudget.requireConversation(encode.apply(messages), limit);
        if (!inputFits.test(messages)) throw new ContextBudget.Exceeded();
    }

    static void fit(
            List<Models.Message> messages,
            int limit,
            Function<Object, String> encode,
            java.util.function.Predicate<List<Models.Message>> inputFits) {
        try {
            require(messages, limit, encode, inputFits);
            return;
        } catch (ContextBudget.Exceeded full) {
        }
        int lastTool = -1;
        for (int i = 0; i < messages.size(); i++)
            if ("assistant".equals(messages.get(i).role())
                    && messages.get(i).tool_calls() != null
                    && !messages.get(i).tool_calls().isEmpty()) lastTool = i;
        for (int i = 0; i < lastTool; i++) {
            var old = messages.get(i);
            if ("tool".equals(old.role()))
                messages.set(
                        i,
                        new Models.Message(
                                "tool", archive(old.content()), null, old.tool_call_id()));

            try {
                require(messages, limit, encode, inputFits);
                return;
            } catch (ContextBudget.Exceeded full) {
            }
        }
        // Retire complete old call/result exchanges together, never leave dangling tool IDs.
        while (true) {
            int first = -1, last = -1;
            for (int i = 0; i < messages.size(); i++)
                if ("assistant".equals(messages.get(i).role())
                        && messages.get(i).tool_calls() != null
                        && !messages.get(i).tool_calls().isEmpty()) {
                    if (first < 0) first = i;
                    last = i;
                }
            if (first < 0 || first == last) break;
            var expected = new HashSet<String>();
            messages.get(first).tool_calls().forEach(c -> expected.add(c.id()));
            int end = first + 1;
            while (end < messages.size() && "tool".equals(messages.get(end).role())) {
                expected.remove(messages.get(end).tool_call_id());
                end++;
            }
            if (!expected.isEmpty()) break;
            var notes = messages.get(first).content();
            messages.subList(first, end).clear();
            if (notes != null && !notes.isBlank())
                messages.add(first, new Models.Message("assistant", notes));
            try {
                require(messages, limit, encode, inputFits);
                return;
            } catch (ContextBudget.Exceeded full) {
            }
        }
        // Parallel reads can produce several large results in the newest exchange.
        // Archive older observations within that exchange too, retaining the freshest
        // full result and every call/result ID pair. Only read-only histories use this.
        int latestResult = -1;
        for (int i = 0; i < messages.size(); i++)
            if ("tool".equals(messages.get(i).role())) latestResult = i;
        for (int i = 0; i < latestResult; i++)
            if ("tool".equals(messages.get(i).role())) {
                var old = messages.get(i);
                messages.set(
                        i,
                        new Models.Message(
                                "tool", archive(old.content()), null, old.tool_call_id()));
                try {
                    require(messages, limit, encode, inputFits);
                    return;
                } catch (ContextBudget.Exceeded full) {
                }
            }
        require(messages, limit, encode, inputFits);
    }
}
