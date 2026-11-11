package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/** Local monotonic intervals; identifiers belong in logs, never histogram labels. */
@Component
public final class FirstOutputTelemetry {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(FirstOutputTelemetry.class);
    private final Timer modelFirstText, firstTextCommit;
    private final LongSupplier nanos, millis;

    @org.springframework.beans.factory.annotation.Autowired
    public FirstOutputTelemetry(MeterRegistry meters) {
        this(meters, System::nanoTime, System::currentTimeMillis);
    }

    FirstOutputTelemetry(MeterRegistry meters, LongSupplier nanos, LongSupplier millis) {
        this.nanos = nanos;
        this.millis = millis;
        modelFirstText = timer(meters, "model_first_text");
        firstTextCommit = timer(meters, "first_text_to_commit");
    }

    private static Timer timer(MeterRegistry meters, String stage) {
        return Timer.builder("agent.first.output.latency")
                .tag("stage", stage)
                .description(
                        "Local first-text intervals; excludes client receipt and does not count"
                                + " empty/tool-only responses")
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(90))
                .publishPercentileHistogram()
                .register(meters);
    }

    private record Stamp(long nanos, long millis) {}

    private Stamp stamp() {
        return new Stamp(nanos.getAsLong(), millis.getAsLong());
    }

    private static long elapsed(Stamp from, Stamp to) {
        return Math.max(0, to.nanos() - from.nanos());
    }

    private static void record(Timer timer, long elapsed) {
        try {
            timer.record(elapsed, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            /* Diagnostics must not change execution. */
        }
    }

    public Tracker track(String run, String session, long epoch, String parent) {
        return new Tracker(run, session, epoch, parent);
    }

    /** One tracker per fenced execution attempt, with no global task registry. */
    public final class Tracker {
        private final String run, session, trace;
        private final long epoch;
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicReference<Stamp> firstText = new AtomicReference<>(),
                firstCommit = new AtomicReference<>();

        private Tracker(String run, String session, long epoch, String parent) {
            this.run = run;
            this.session = session;
            this.epoch = epoch;
            trace = ExecutionTelemetry.validParent(parent) ? parent.substring(3, 35) : "";
        }

        public Request request() {
            return new Request(this, requests.incrementAndGet());
        }

        public void text() {
            if (firstText.get() == null) text(stamp());
        }

        private void text(Stamp at) {
            if (firstText.compareAndSet(null, at)) log("first_text_received", 0, at, 0);
        }

        /** Call only after the first successful fenced text-output transaction returns. */
        public void committed() {
            if (firstCommit.get() != null) return;
            var received = firstText.get();
            if (received == null) return;
            var at = stamp();
            if (!firstCommit.compareAndSet(null, at)) return;
            long elapsed = elapsed(received, at);
            record(firstTextCommit, elapsed);
            log("first_text_committed", 0, at, elapsed);
        }

        private void log(String stage, int request, Stamp at, long elapsed) {
            try {
                LOG.info(
                        "operation=first_output stage={} trace_id={} run_id={} session_id={}"
                            + " execution_epoch={} model_request={} observed_at={} elapsed_ms={}",
                        stage,
                        trace,
                        run,
                        session,
                        epoch,
                        request,
                        at.millis(),
                        elapsed / 1_000_000.0);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** A tool-only first turn must not inflate the next turn's model TTFT. */
    public final class Request {
        private final Tracker tracker;
        private final int index;
        private final Stamp started = stamp();
        private final AtomicReference<Stamp> first = new AtomicReference<>();

        private Request(Tracker tracker, int index) {
            this.tracker = tracker;
            this.index = index;
            tracker.log("model_request", index, started, 0);
        }

        public void text() {
            if (first.get() != null) return;
            var at = stamp();
            if (!first.compareAndSet(null, at)) return;
            long elapsed = elapsed(started, at);
            record(modelFirstText, elapsed);
            tracker.text(at);
            tracker.log("model_first_text", index, at, elapsed);
        }
    }
}
