package org.streamagent.worker.execution;

import org.streamagent.proto.ServerEvent;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/** Bounded batching before durable sequence assignment; never merge across audio/control events. */
public final class OutputBatching {
    private OutputBatching() {}

    public static Flux<ServerEvent> apply(Flux<ServerEvent> source, Consumer<String> metric) {
        return source.doOnNext(
                        event -> {
                            if (event.getType().equals("text.delta")) metric.accept("input");
                        })
                .switchOnFirst(
                        (first, replay) -> {
                            if (!first.hasValue()) return replay;
                            // The first event follows downstream demand immediately. switchOnFirst
                            // retains one upstream subscription; replay includes that same event,
                            // so only the remainder enters the existing bounded batching path.
                            return Flux.concat(
                                    Mono.just(first.get()),
                                    replay.skip(1)
                                            .bufferTimeout(16, Duration.ofMillis(25), true)
                                            .concatMapIterable(OutputBatching::merge, 1));
                        });
    }

    /** Bounded synchronous equivalent for external engines; first text is immediate. */
    public static Preview preview(Consumer<String> downstream) {
        return new Preview(downstream);
    }

    public static final class Preview implements Consumer<String> {
        private final Consumer<String> downstream;
        private final StringBuilder pending = new StringBuilder();
        private boolean first = true;
        private int chunks;
        private long since;

        private Preview(Consumer<String> downstream) {
            this.downstream = Objects.requireNonNull(downstream);
        }

        @Override
        public void accept(String text) {
            if (first) {
                first = false;
                downstream.accept(text);
                return;
            }
            if (pending.length() + text.length() > 4096) flush();
            if (chunks == 0) since = System.nanoTime();
            pending.append(text);
            chunks++;
            if (chunks >= 16 || pending.length() >= 4096
                    || System.nanoTime() - since >= Duration.ofMillis(25).toNanos()) flush();
        }

        public void flush() {
            if (chunks == 0) return;
            String text = pending.toString();
            discard();
            downstream.accept(text);
        }

        public void discard() {
            pending.setLength(0);
            chunks = 0;
        }
    }

    static List<ServerEvent> merge(List<ServerEvent> events) {
        var result = new ArrayList<ServerEvent>();
        ServerEvent.Builder pending = null;
        for (var event : events) {
            if (!event.getType().equals("text.delta")) {
                if (pending != null) {
                    result.add(pending.build());
                    pending = null;
                }
                result.add(event);
                continue;
            }
            if (pending != null && pending.getText().length() + event.getText().length() > 4096) {
                result.add(pending.build());
                pending = null;
            }
            if (pending == null) pending = event.toBuilder();
            else pending.setText(pending.getText() + event.getText());
        }
        if (pending != null) result.add(pending.build());
        return result;
    }
}
