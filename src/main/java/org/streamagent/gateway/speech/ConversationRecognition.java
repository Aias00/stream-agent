package org.streamagent.gateway.speech;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.conversation.*;
import org.streamagent.domain.speech.StreamingAsr;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Socket owns provider resources. Durable input owns accounting and exactly-once model submission.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class ConversationRecognition {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry;

    private final ConversationInputs inputs;
    private final StreamingAsr provider;

    public ConversationRecognition(ConversationInputs inputs, StreamingAsr provider) {
        this.inputs = inputs;
        this.provider = provider;
    }

    public final class Recording implements AutoCloseable {
        private final Conversations.Connection connection;
        private final ConversationInputs.Input input;
        private volatile boolean succeeded;
        private final AtomicBoolean firstPartial = new AtomicBoolean();
        private volatile long firstAudio;
        private org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope trace;
        private final long started = System.nanoTime();
        private volatile long lastAudio = started;
        private final AtomicBoolean finishing = new AtomicBoolean();
        private StreamingAsr.Session session;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Recording(Conversations.Connection connection, ConversationInputs.Input input) {
            this.connection = connection;
            this.input = input;
        }

        public String id() {
            return input.id();
        }

        public synchronized void append(byte[] pcm) {
            if (closed.get()) throw new ApiProblem(409, "AUDIO_INPUT_NOT_ACTIVE");
            try {
                inputs.append(connection, input, pcm.length);
                if (firstAudio == 0) firstAudio = System.nanoTime();
                session.append(pcm);
                lastAudio = System.nanoTime();
            } catch (RuntimeException failure) {
                fail();
                throw failure;
            }
        }

        public synchronized Conversations.Turn finish(String command) {
            if (closed.get()) throw new ApiProblem(409, "AUDIO_INPUT_NOT_ACTIVE");
            finishing.set(true);
            String text;
            try {
                text =
                        session.finish()
                                .toCompletableFuture()
                                .get(
                                        Math.min(
                                                input.policy().totalSeconds(),
                                                firstPartial.get()
                                                        ? input.policy().idleSeconds()
                                                        : input.policy().firstPacketSeconds()),
                                        TimeUnit.SECONDS);
                if (text == null || text.isBlank() || text.length() > 4000)
                    throw new IllegalStateException("invalid ASR final");
            } catch (Exception failure) {
                boolean cancelled = closed.get();
                if (trace != null) {
                    if (cancelled) trace.cancelled();
                    else trace.error("asr_failed");
                }
                try {
                    inputs.terminate(input.id(), cancelled ? "CANCELLED" : "ASR_FAILED");
                } finally {
                    close();
                }
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new ApiProblem(
                        cancelled ? 409 : 502, cancelled ? "ASR_CANCELLED" : "ASR_FAILED");
            }
            try {
                inputs.finalizeInput(
                        connection, input, command, text, trace == null ? "" : trace.parent());
                succeeded = true;
                var turn =
                        inputs.dispatch(
                                connection.caller(),
                                connection.conversationId(),
                                input.id(),
                                command,
                                connection);
                if (trace != null) {
                    trace.tag("run.id", turn.runId());
                    trace.tag("api.turn_id", turn.id());
                }
                return turn;
            } finally {
                close();
            }
        }

        public void checkDeadline() {
            long now = System.nanoTime();
            if (!finishing.get()
                    && firstAudio != 0
                    && !firstPartial.get()
                    && now - firstAudio
                            > TimeUnit.SECONDS.toNanos(input.policy().firstPacketSeconds())) {
                if (trace != null) trace.error("asr_first_response_timeout");
                inputs.terminate(input.id(), "ASR_FIRST_RESPONSE_TIMEOUT");
                close();
                throw new ApiProblem(408, "ASR_FIRST_RESPONSE_TIMEOUT");
            }
            if (now - started
                            > TimeUnit.SECONDS.toNanos(
                                    input.policy().maxInputSeconds()
                                            + input.policy().totalSeconds())
                    || !finishing.get()
                            && (now - started
                                            > TimeUnit.SECONDS.toNanos(
                                                    input.policy().maxInputSeconds())
                                    || now - lastAudio
                                            > TimeUnit.SECONDS.toNanos(
                                                    input.policy().idleSeconds()))) {
                inputs.terminate(input.id(), "ASR_DEADLINE_EXCEEDED");
                close();
                throw new ApiProblem(408, "ASR_DEADLINE_EXCEEDED");
            }
        }

        private void fail() {
            if (trace != null) trace.error("asr_failed");
            inputs.terminate(input.id(), "ASR_FAILED");
            close();
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    if (session != null) session.close();
                } finally {
                    try {
                        inputs.terminate(input.id(), "CANCELLED");
                    } finally {
                        if (trace != null) {
                            if (!succeeded) trace.cancelled();
                            trace.close();
                        }
                    }
                }
            }
        }
    }

    public Conversations.Turn retryEnd(Conversations.Connection connection, String command) {
        return inputs.retryEnd(connection, command);
    }

    public Recording start(
            Conversations.Connection connection, String command, Consumer<String> partial) {
        var input = inputs.start(connection, command);
        var recording = new Recording(connection, input);
        try {
            if (telemetry != null)
                recording.trace =
                        telemetry.detached(
                                "agent.input.asr",
                                telemetry.context(),
                                java.util.Map.of(
                                        "api.conversation_id",
                                        connection.conversationId(),
                                        "api.input_id",
                                        input.id(),
                                        "langfuse.observation.type",
                                        "span"));
            recording.session =
                    provider.open(
                            input.policy().asr().route(),
                            new StreamingAsr.Request(
                                    input.id(),
                                    input.policy().asr().model(),
                                    16000,
                                    input.policy().maxInputSeconds()),
                            text -> {
                                if (text == null || text.length() > 4000)
                                    throw new ApiProblem(502, "ASR_PARTIAL_INVALID");
                                inputs.partial(
                                        connection,
                                        input,
                                        () -> {
                                            recording.firstPartial.set(true);
                                            partial.accept(text);
                                        });
                            });
            return recording;
        } catch (Exception failure) {
            recording.fail();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ApiProblem(502, "ASR_CONNECT_FAILED");
        }
    }
}
