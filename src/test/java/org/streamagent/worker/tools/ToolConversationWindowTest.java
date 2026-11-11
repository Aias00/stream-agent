package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.Models;

import java.util.*;

class ToolConversationWindowTest {
    @Test
    void rollingWindowRetainsInstructionsAndLatestEvidenceWithoutDanglingCalls() {
        var messages = new ArrayList<Models.Message>();
        messages.add(new Models.Message("system", "required original instructions"));
        messages.add(new Models.Message("user", "pinned resource IDs"));
        for (int i = 0; i < 30; i++) {
            messages.add(
                    new Models.Message(
                            "assistant",
                            "public evidence summary " + i,
                            List.of(
                                    new Models.ToolCall(
                                            "call-" + i,
                                            "function",
                                            new Models.FunctionCall("resource_diff", "{}"))),
                            null));
            messages.add(
                    new Models.Message(
                            "tool", "observation " + i + "x".repeat(2000), null, "call-" + i));
        }
        var json = new ObjectMapper();
        ToolConversationWindow.fit(
                messages,
                6000,
                o -> {
                    try {
                        return json.writeValueAsString(o);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
        assertEquals("required original instructions", messages.get(0).content());
        assertEquals("pinned resource IDs", messages.get(1).content());
        assertTrue(messages.getLast().content().startsWith("observation 29"));
        for (int i = 0; i < 30; i++) {
            final String note = "public evidence summary " + i;
            assertTrue(messages.stream().anyMatch(m -> note.equals(m.content())));
        }
        var calls = new HashSet<String>();
        for (var m : messages) {
            if (m.tool_calls() != null) m.tool_calls().forEach(c -> calls.add(c.id()));
            if ("tool".equals(m.role())) assertTrue(calls.remove(m.tool_call_id()));
        }
        assertTrue(calls.isEmpty());
    }

    @Test
    void latestParallelExchangeCanArchiveOlderReadResultsWithoutBreakingPairing() {
        var messages = new ArrayList<Models.Message>();
        messages.add(new Models.Message("system", "required instructions"));
        var calls = new ArrayList<Models.ToolCall>();
        for (int i = 0; i < 4; i++)
            calls.add(
                    new Models.ToolCall(
                            "call-" + i,
                            "function",
                            new Models.FunctionCall("resource_read", "{}")));
        messages.add(new Models.Message("assistant", "read independent sources", calls, null));
        for (int i = 0; i < 4; i++)
            messages.add(
                    new Models.Message(
                            "tool", "result-" + i + "x".repeat(3000), null, "call-" + i));
        var json = new ObjectMapper();
        ToolConversationWindow.fit(
                messages,
                5000,
                o -> {
                    try {
                        return json.writeValueAsString(o);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
        assertEquals("required instructions", messages.getFirst().content());
        assertEquals(4, messages.get(1).tool_calls().size());
        assertTrue(messages.getLast().content().startsWith("result-3"));
        for (int i = 0; i < 4; i++) assertEquals("call-" + i, messages.get(2 + i).tool_call_id());
    }

    @Test
    void wireBudgetIncludesUtf8AndToolSchemaOverheadEvenBelowCharacterLimit() {
        var messages = new ArrayList<Models.Message>();
        messages.add(new Models.Message("system", "required"));
        for (int i = 0; i < 4; i++) {
            messages.add(
                    new Models.Message(
                            "assistant",
                            "verified note " + i,
                            List.of(
                                    new Models.ToolCall(
                                            "c" + i,
                                            "function",
                                            new Models.FunctionCall("read", "{}"))),
                            null));
            messages.add(new Models.Message("tool", "中文".repeat(1000), null, "c" + i));
        }
        var mapper = new ObjectMapper();
        java.util.function.Function<Object, String> encode =
                o -> {
                    try {
                        return mapper.writeValueAsString(o);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                };
        java.util.function.Predicate<List<Models.Message>> fits =
                m ->
                        encode.apply(m).getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                                        + 5000
                                <= 14000;
        assertTrue(encode.apply(messages).length() < 20000);
        assertFalse(fits.test(messages));
        ToolConversationWindow.fit(messages, 20000, encode, fits);
        assertTrue(fits.test(messages));
        assertEquals("required", messages.getFirst().content());
        assertEquals("中文".repeat(1000), messages.getLast().content());
        var ids = new HashSet<String>();
        for (var m : messages) {
            if (m.tool_calls() != null) m.tool_calls().forEach(c -> ids.add(c.id()));
            if ("tool".equals(m.role())) assertTrue(ids.remove(m.tool_call_id()));
        }
        assertTrue(ids.isEmpty());
    }
}
