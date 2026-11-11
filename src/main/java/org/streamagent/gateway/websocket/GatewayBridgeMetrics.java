package org.streamagent.gateway.websocket;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

import reactor.core.publisher.SignalType;

import java.util.concurrent.TimeUnit;

/** Fixed dimensions only; receipt/forwarding counters do not assert remote consumption. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class GatewayBridgeMetrics {
    private final Counter[] received, forwarded;
    private final Counter ping, pong, other, timeout, error;
    private final Timer ready, readyError, readyCancelled, send, sendError;

    public GatewayBridgeMetrics(MeterRegistry meters) {
        received = counters(meters, "received");
        forwarded = counters(meters, "forwarded");
        ping = meters.counter("agent.gateway.outbound", "type", "heartbeat.ping");
        pong = meters.counter("agent.gateway.outbound", "type", "heartbeat.pong");
        other = meters.counter("agent.gateway.outbound", "type", "other");
        timeout = meters.counter("agent.gateway.bridge.failures", "reason", "timeout");
        error = meters.counter("agent.gateway.bridge.failures", "reason", "other");
        ready = timer(meters, "complete");
        readyError = timer(meters, "error");
        readyCancelled = timer(meters, "cancelled");
        send =
                Timer.builder("agent.gateway.grpc.send")
                        .tag("outcome", "complete")
                        .publishPercentileHistogram()
                        .register(meters);
        sendError =
                Timer.builder("agent.gateway.grpc.send")
                        .tag("outcome", "error")
                        .publishPercentileHistogram()
                        .register(meters);
    }

    private static Counter[] counters(MeterRegistry meters, String stage) {
        return new Counter[] {
            meters.counter("agent.gateway.inbound", "stage", stage, "type", "other"),
            meters.counter("agent.gateway.inbound", "stage", stage, "type", "heartbeat")
        };
    }

    private static Timer timer(MeterRegistry meters, String outcome) {
        return Timer.builder("agent.gateway.ready.wait")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .register(meters);
    }

    public void received(boolean heartbeat) {
        received[heartbeat ? 1 : 0].increment();
    }

    public void forwarded(boolean heartbeat) {
        forwarded[heartbeat ? 1 : 0].increment();
    }

    public void outbound(String type) {
        switch (type) {
            case "heartbeat.ping" -> ping.increment();
            case "heartbeat.pong" -> pong.increment();
            default -> other.increment();
        }
    }

    public void readyWait(long began, SignalType signal) {
        (signal == SignalType.ON_COMPLETE
                        ? ready
                        : signal == SignalType.CANCEL ? readyCancelled : readyError)
                .record(System.nanoTime() - began, TimeUnit.NANOSECONDS);
    }

    public void sent(long began, boolean success) {
        (success ? send : sendError).record(System.nanoTime() - began, TimeUnit.NANOSECONDS);
    }

    public void failed(Throwable failure) {
        (failure instanceof java.util.concurrent.TimeoutException ? timeout : error).increment();
    }
}
