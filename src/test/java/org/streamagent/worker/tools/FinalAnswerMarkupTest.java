package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class FinalAnswerMarkupTest {
    @Test
    void forcedFinalAnswerCannotSucceedWithUnexecutedProviderToolMarkup() {
        assertDoesNotThrow(
                () ->
                        AgentTools.requireFinalAnswer(
                                "I would like to propose a contributor."
                                        + " https://github.com/apache/shenyu/pull/1"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        AgentTools.requireFinalAnswer(
                                "<tool_calls:abc>\n<tool_call:abc>resource_read<tool_sep:abc>"));
        assertThrows(
                IllegalStateException.class,
                () -> AgentTools.requireFinalAnswer("partial output <tool_" + "calls:split>"));
    }
}
