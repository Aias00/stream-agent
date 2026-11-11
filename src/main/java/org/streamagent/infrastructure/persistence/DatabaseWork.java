package org.streamagent.infrastructure.persistence;

import reactor.core.publisher.Mono;

import java.util.concurrent.Callable;

/** Admitted database work; cancellation must not interrupt shared database I/O. */
public interface DatabaseWork {
    <T> Mono<T> call(Callable<T> work);
}
