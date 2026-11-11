package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class ChatToolIndexCompatibilityTest {
    final ObjectMapper json = new ObjectMapper();

    @Test
    void singleFullCallWithoutIndexIsUnambiguous() throws Exception {
        var v = new ChatStreamValidator(true);
        v.accept(
                json.readTree(
                        "{\"delta\":{\"tool_calls\":[{\"id\":\"call\",\"type\":\"function\",\"function\":{\"name\":\"resource_diff\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}"));
        assertEquals("resource_diff", v.finish().getFirst().function().name());
    }

    @Test
    void missingIndexOnArgumentOnlyContinuationUsesTheOnlyOpenCall() throws Exception {
        var v = new ChatStreamValidator(true);
        v.accept(
                json.readTree(
                        "{\"delta\":{\"tool_calls\":[{\"index\":\"0\",\"id\":\"call\",\"type\":\"function\",\"function\":{\"name\":\"resource_read\",\"arguments\":\"{\"}}]}}"));
        v.accept(
                json.readTree(
                        "{\"delta\":{\"tool_calls\":[{\"function\":{\"arguments\":\"}\"}}]},\"finish_reason\":\"tool_calls\"}"));
        assertEquals("{}", v.finish().getFirst().function().arguments());
    }

    @Test
    void repeatedCompleteMetadataIsNotConcatenatedButArgumentsStillAre() throws Exception {
        var v = new ChatStreamValidator(true);
        for (String piece : java.util.List.of("{\"x\":\"", "aa", "aa", "\"}")) {
            var call = json.createObjectNode().put("id", "call_echo").put("type", "function");
            call.putObject("function").put("name", "resource_read").put("arguments", piece);
            var choice = json.createObjectNode();
            choice.putObject("delta").putArray("tool_calls").add(call);
            v.accept(choice);
        }
        v.accept(json.readTree("{\"delta\":{},\"finish_reason\":\"tool_calls\"}"));
        var call = v.finish().getFirst();
        assertEquals("call_echo", call.id());
        assertEquals("resource_read", call.function().name());
        assertEquals("aaaa", json.readTree(call.function().arguments()).path("x").asText());
    }

    @Test
    void boundedWideProposalCanReachRuntimeCapacityFeedback() throws Exception {
        var v = new ChatStreamValidator(true);
        var choice = json.createObjectNode();
        var calls = choice.putObject("delta").putArray("tool_calls");
        for (int i = 0; i < 5; i++) {
            var call =
                    calls.addObject()
                            .put("index", i)
                            .put("id", "call-" + i)
                            .put("type", "function");
            call.putObject("function").put("name", "resource_read").put("arguments", "{}");
        }
        choice.put("finish_reason", "tool_calls");
        v.accept(choice);
        assertEquals(5, v.finish().size());
    }

    @Test
    void ambiguousParallelMissingIndexAndOutOfRangeStayRejected() throws Exception {
        var v = new ChatStreamValidator(true);
        assertThrows(
                IllegalStateException.class,
                () -> v.accept(json.readTree("{\"delta\":{\"tool_calls\":[{\"index\":-1}]}}")));
        var other = new ChatStreamValidator(true);
        assertThrows(
                IllegalStateException.class,
                () -> other.accept(json.readTree("{\"delta\":{\"tool_calls\":[{},{}]}}")));
    }

    @Test
    void sparseCumulativeIndexesPreserveParallelArgumentAssociation() throws Exception {
        var v = new ChatStreamValidator(true);
        var initial = json.createObjectNode();
        var calls = initial.putObject("delta").putArray("tool_calls");
        for (int index : new int[] {31, 17}) {
            var call =
                    calls.addObject()
                            .put("index", index)
                            .put("id", "call-" + index)
                            .put("type", "function");
            call.putObject("function").put("name", "resource_read").put("arguments", "{");
        }
        v.accept(initial);
        for (int index : new int[] {17, 31}) {
            var next = json.createObjectNode();
            next.putObject("delta")
                    .putArray("tool_calls")
                    .addObject()
                    .put("index", String.valueOf(index))
                    .putObject("function")
                    .put("arguments", "\"index\":" + index + "}");
            v.accept(next);
        }
        v.accept(json.readTree("{\"delta\":{},\"finish_reason\":\"tool_calls\"}"));
        var result = v.finish();
        assertEquals(2, result.size());
        assertEquals("call-17", result.get(0).id());
        assertEquals(17, json.readTree(result.get(0).function().arguments()).path("index").asInt());
        assertEquals(31, json.readTree(result.get(1).function().arguments()).path("index").asInt());
    }

    @Test
    void sparseIndexesCannotBypassTotalCallLimit() throws Exception {
        var v = new ChatStreamValidator(true, 16);
        for (int i = 0; i < 16; i++) {
            var next = json.createObjectNode();
            next.putObject("delta").putArray("tool_calls").addObject().put("index", 100 + i);
            v.accept(next);
        }
        assertThrows(
                IllegalStateException.class,
                () -> v.accept(json.readTree("{\"delta\":{\"tool_calls\":[{\"index\":1000}]}}")));
        for (String invalid : java.util.List.of("-1", "2147483648", "\"2147483648\"", "1.5"))
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            new ChatStreamValidator(true)
                                    .accept(
                                            json.readTree(
                                                    "{\"delta\":{\"tool_calls\":[{\"index\":"
                                                            + invalid
                                                            + "}]}}")));
    }

    @Test
    void fiftyFiveCallProposalReachesRuntimeWithoutRemovingParserBounds() throws Exception {
        var v = new ChatStreamValidator(true);
        var choice = json.createObjectNode();
        var calls = choice.putObject("delta").putArray("tool_calls");
        for (int i = 0; i < 55; i++) {
            var call =
                    calls.addObject()
                            .put("index", i)
                            .put("id", "call-" + i)
                            .put("type", "function");
            call.putObject("function").put("name", "resource_read").put("arguments", "{}");
        }
        choice.put("finish_reason", "tool_calls");
        v.accept(choice);
        assertEquals(55, v.finish().size());
        assertThrows(IllegalArgumentException.class, () -> new ChatStreamValidator(true, 257));
    }
}
