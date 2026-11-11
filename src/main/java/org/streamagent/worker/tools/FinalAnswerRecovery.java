package org.streamagent.worker.tools;

import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;

import java.util.*;
import java.util.function.Supplier;

/** Validate a forced final turn before delivery; never execute proposed tools. */
final class FinalAnswerRecovery {
    static final class UnexecutedToolMarkup extends IllegalStateException {
        UnexecutedToolMarkup() {
            super("final answer contains unexecuted tool markup");
        }
    }

    static Flux<Models.ChatChunk> checked(Supplier<Flux<Models.ChatChunk>> request) {
        return Flux.defer(
                () -> {
                    var text = new StringBuilder();
                    return request.get()
                            .doOnNext(
                                    chunk -> {
                                        if (!chunk.calls().isEmpty())
                                            throw new UnexecutedToolMarkup();
                                        if ((long) text.length() + chunk.content().length() > 65536)
                                            throw new IllegalStateException(
                                                    "final answer transport limit exceeded");
                                        text.append(chunk.content());
                                    })
                            .filter(chunk -> !chunk.content().isEmpty())
                            .collectList()
                            .flatMapMany(
                                    values -> {
                                        AgentTools.requireFinalAnswer(text.toString());
                                        return Flux.fromIterable(values);
                                    });
                });
    }

    static boolean isMarkupFailure(Throwable error) {
        for (int i = 0; i < 16 && error != null; i++, error = error.getCause())
            if (error instanceof UnexecutedToolMarkup) return true;
        return false;
    }
}
