package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.Models;

import java.util.*;

class ReadOnlyProgressTest {
    static Models.ToolCall call(String args) {
        return new Models.ToolCall(
                UUID.randomUUID().toString(),
                "function",
                new Models.FunctionCall("resource_read", args));
    }

    @Test
    void duplicatesAreCanonicalAndNewEvidenceResetsTheStallCounter() {
        var p = new ReadOnlyProgress();
        assertFalse(p.stalled(List.of(call("{\"a\":1,\"b\":2}"))));
        assertFalse(p.stalled(List.of(call("{\"b\":2,\"a\":1}"))));
        assertFalse(p.stalled(List.of(call("{\"a\":1,\"b\":2}"))));
        assertTrue(p.stalled(List.of(call("{\"a\":1,\"b\":2}"))));
        assertFalse(p.stalled(List.of(call("{\"a\":2}"))));
    }

    @Test
    void progressSurvivesObservationCompactionAndDoesNotClaimGapsAreComplete() throws Exception {
        var p = new ReadOnlyProgress();
        var messages = new ArrayList<Models.Message>();
        messages.add(new Models.Message("system", "original"));
        var json = new ObjectMapper();
        for (int start : List.of(0, 14, 7)) {
            var value =
                    Map.of(
                            "offset",
                            start,
                            "next_offset",
                            start + 7,
                            "total_characters",
                            21,
                            "text",
                            "1234567",
                            "resource_id",
                            "head",
                            "base_resource_id",
                            "base",
                            "sha256",
                            "sha",
                            "path",
                            "");
            p.observe(
                    "resource_diff",
                    json.writeValueAsString(Map.of("ok", true, "value", value)),
                    messages);
            String state = messages.getFirst().content();
            assertTrue(state.contains("ENGINE_READ_PROGRESS"));
            assertEquals(start == 7, state.contains("\"complete\":true"));
        }
        assertEquals(2, messages.size());
        assertEquals("original", messages.getLast().content());
        assertTrue(messages.getFirst().content().contains("\"next_unread_offset\":21"));
    }

    @Test
    void largeSingleDiffCompletesAcrossRollingWindows() throws Exception {
        var progress = new ReadOnlyProgress();
        var messages = new ArrayList<Models.Message>();
        var json = new ObjectMapper();
        messages.add(new Models.Message("system", "original"));
        int total = 617464;
        for (int start = 0; start < total; start += 7000) {
            int end = Math.min(total, start + 7000);
            String id = "page-" + start;
            var value =
                    Map.of(
                            "offset",
                            start,
                            "next_offset",
                            end,
                            "total_characters",
                            total,
                            "text",
                            "x".repeat(end - start),
                            "resource_id",
                            "head",
                            "base_resource_id",
                            "base",
                            "sha256",
                            "sha",
                            "path",
                            "");
            String response = json.writeValueAsString(Map.of("ok", true, "value", value));
            messages.add(
                    new Models.Message(
                            "assistant",
                            "",
                            List.of(
                                    new Models.ToolCall(
                                            id,
                                            "function",
                                            new Models.FunctionCall("resource_diff", "{}"))),
                            null));
            messages.add(new Models.Message("tool", response, null, id));
            progress.observe("resource_diff", response, messages);
            ToolConversationWindow.fit(
                    messages,
                    18000,
                    o -> {
                        try {
                            return json.writeValueAsString(o);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
            assertTrue(messages.getFirst().content().contains("\"next_unread_offset\":" + end));
        }
        assertTrue(messages.getFirst().content().contains("\"complete\":true"));
    }
}
