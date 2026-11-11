package org.streamagent.domain.speech;

import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Deployment adapter SPI. partial is provisional; finish resolves one complete utterance, not a
 * delta.
 */
public interface StreamingAsr {
    record Request(String inputId, String model, int sampleRate, int maxSeconds) {}

    interface Session extends AutoCloseable {
        void append(byte[] pcm);

        CompletionStage<String> finish();

        void close();
    }

    Session open(String route, Request request, Consumer<String> partial) throws Exception;

    boolean supports(String route);
}
