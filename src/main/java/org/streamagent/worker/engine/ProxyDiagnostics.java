package org.streamagent.worker.engine;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Fixed metadata only. One state per admitted request; no exception messages or request data. */
final class ProxyDiagnostics {
    private static final java.util.Set<String> FINISH_REASONS =
            java.util.Set.of(
                    "missing",
                    "other",
                    "stop",
                    "length",
                    "tool_calls",
                    "content_filter",
                    "network_error");
    private long ordinal;
    private State latest;

    synchronized State begin() {
        ordinal = Math.min(1_000_000_000L, ordinal + 1);
        latest = new State(ordinal);
        return latest;
    }

    synchronized Map<String, Object> snapshot(String run, long epoch) {
        return snapshot(run, epoch, false);
    }

    synchronized Map<String, Object> snapshot(String run, long epoch, boolean revoked) {
        var result = latest == null ? new State(0).snapshot() : latest.snapshot();
        result.put("runId", run.matches("[A-Za-z0-9_-]{1,80}") ? run : "redacted");
        result.put("epoch", epoch);
        result.put("scope", "latest_admitted_proxy_request_not_all_http_attempts");
        result.put("grantRevokedAtSnapshot", revoked);
        return Collections.unmodifiableMap(result);
    }

    static final class State {
        private final long ordinal;
        private Integer upstreamStatus, localStatus;
        private Boolean responseHeadersCommitted;
        private String terminal, callId = "unavailable";
        private ProxyUsageParser.Observation observation =
                new ProxyUsageParser.Observation(false, false, "missing", false);

        State(long ordinal) {
            this.ordinal = ordinal;
            terminal = ordinal == 0 ? "UNKNOWN" : "ACTIVE";
        }

        synchronized void call(String id) {
            if (id != null && id.matches("[a-f0-9-]{36}")) callId = id;
        }

        synchronized void upstream(int status) {
            if (status < 100 || status > 599) return;
            upstreamStatus = status;
            if (status < 200 || status >= 300) terminal = "UPSTREAM_HTTP_REJECT";
        }

        synchronized void local(int status) {
            if (status >= 100 && status <= 599) localStatus = status;
        }

        synchronized void observe(ProxyUsageParser.Observation value) {
            if (value == null) return;
            String finish = value.finishReason();
            boolean allowed = finish != null && FINISH_REASONS.contains(finish);
            observation =
                    allowed
                            ? value
                            : new ProxyUsageParser.Observation(
                                    value.done(), value.errorKey(), "other", false);
        }

        synchronized void headers(boolean committed) {
            responseHeadersCommitted = committed;
        }

        synchronized void complete() {
            if (terminal.equals("ACTIVE")) terminal = "COMPLETE";
        }

        synchronized void cancel() {
            if (terminal.equals("ACTIVE")) terminal = "SUBSCRIBER_CANCEL";
        }

        synchronized void failure(Throwable failure) {
            // Type only: never inspect text, arbitrary codes, stack frames or cause contents.
            var unwrapped = reactor.core.Exceptions.unwrap(failure);
            if (unwrapped instanceof java.util.concurrent.TimeoutException)
                terminal = "TIMEOUT_EXCEPTION";
            else if (unwrapped instanceof java.util.concurrent.CancellationException)
                terminal = "CANCEL_EXCEPTION";
            else if (unwrapped instanceof reactor.netty.http.client.PrematureCloseException)
                terminal = "PEER_TRANSPORT_EXCEPTION";
            else if (unwrapped instanceof java.io.IOException) terminal = "IO_EXCEPTION";
            else terminal = "OTHER_EXCEPTION";
        }

        synchronized LinkedHashMap<String, Object> snapshot() {
            var result = new LinkedHashMap<String, Object>();
            result.put("requestOrdinal", ordinal);
            result.put("accountingCallId", callId);
            result.put("configuredUpstreamStatus", upstreamStatus);
            result.put("locallyGeneratedStatus", localStatus);
            result.put("responseHeadersCommittedAtTerminal", responseHeadersCommitted);
            result.put("terminal", terminal);
            result.put("sseDoneSeen", observation.done());
            result.put("sseErrorKeySeen", observation.errorKey());
            result.put("finishReason", observation.finishReason());
            result.put("sseObservationValid", observation.valid());
            return result;
        }
    }
}
