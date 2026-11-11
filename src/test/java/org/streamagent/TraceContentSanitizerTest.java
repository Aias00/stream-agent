package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.observability.TraceContentSanitizer;

class TraceContentSanitizerTest {
    @Test
    void credentialsAreRemovedFromNestedMessagesAndToolArguments() {
        var s = new TraceContentSanitizer();
        String result =
                s.sanitize(
                        "input",
                        "{\"messages\":[{\"content\":\"Contact alice@example.com Bearer"
                            + " secretbearer123"
                            + " password=private\",\"arguments\":\"{\\\"api_key\\\":\\\"nested-private\\\"}\"}],\"refresh_token\":\"refresh-private\",\"reasoning_content\":\"hidden-private\"}");
        for (String secret :
                new String[] {
                    "alice@example.com",
                    "secretbearer123",
                    "nested-private",
                    "refresh-private",
                    "hidden-private",
                    "password=private"
                }) assertFalse(result.contains(secret), secret);
        assertTrue(result.contains("REDACTED"));
    }

    @Test
    void plainAnswerRemainsReadableWithoutPrivateReasoning() {
        var s = new TraceContentSanitizer();
        assertEquals("Hello world", s.sanitize("output", "Hello world"));
        String result =
                s.sanitize("output", "<think>hidden</think>Answer GOCSPX-privatecredential123");
        assertFalse(result.contains("hidden"));
        assertFalse(result.contains("privatecredential123"));
        assertTrue(result.contains("Answer"));
    }

    @Test
    void taskInputAndFinalOutputUseSanitizedContentAndFenceEpoch() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var telemetry =
                    org.mockito.Mockito.mock(
                            org.streamagent.infrastructure.observability.ExecutionTelemetry.class);
            var span =
                    org.mockito.Mockito.mock(
                            org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope
                                    .class);
            var task =
                    new org.streamagent.infrastructure.observability.TaskTelemetry(f.db, telemetry);
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("sanitizer", new TraceContentSanitizer());
            org.springframework.test.util.ReflectionTestUtils.setField(
                    task,
                    "sanitizers",
                    beans.getBeanProvider(org.streamagent.domain.model.AiContentSanitizer.class));
            org.springframework.test.util.ReflectionTestUtils.setField(
                    task, "contentMode", "redacted");
            f.db.update(
                    "INSERT INTO agent_session(session_id,token_hash,client_stream_id,created_at)"
                            + " VALUES('session','hash','stream',0)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,created_at,updated_at,execution_epoch)"
                        + " VALUES('run','session','command','COMPLETED','question"
                        + " password=private','answer Bearer privatetoken',0,0,1)");
            task.input(
                    span,
                    new org.streamagent.infrastructure.observability.TaskTelemetry.Link(
                            "", java.util.Map.of("run.id", "run"), 0, 0));
            task.output(span, "run", 1);
            org.mockito.Mockito.verify(span)
                    .tag("langfuse.observation.input", "question password=[REDACTED]");
            org.mockito.Mockito.verify(span)
                    .tag("langfuse.observation.output", "answer [REDACTED_TOKEN]");
            org.mockito.Mockito.clearInvocations(span);
            task.output(span, "run", 2);
            org.mockito.Mockito.verify(span, org.mockito.Mockito.never())
                    .tag("langfuse.observation.output", "answer [REDACTED_TOKEN]");
        }
    }
}
