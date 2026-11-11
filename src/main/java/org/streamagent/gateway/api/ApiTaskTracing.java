package org.streamagent.gateway.api;

import io.micrometer.observation.Observation;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.handler.TracingObservationHandler;

import org.springframework.http.server.reactive.ServerHttpRequest;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;

import reactor.util.context.ContextView;

/** Captures only a validated observation parent, never authorization or request content. */
public final class ApiTaskTracing {
    private ApiTaskTracing() {}

    public static String parent(ServerHttpRequest request, ContextView context) {
        try {
            Object current = context.getOrDefault(ObservationThreadLocalAccessor.KEY, null);
            if (current instanceof Observation observation) {
                TracingObservationHandler.TracingContext tracing =
                        observation
                                .getContextView()
                                .get(TracingObservationHandler.TracingContext.class);
                if (tracing != null && tracing.getSpan() != null) {
                    var span = tracing.getSpan().context();
                    String parent =
                            "00-"
                                    + span.traceId()
                                    + "-"
                                    + span.spanId()
                                    + "-"
                                    + (Boolean.TRUE.equals(span.sampled()) ? "01" : "00");
                    if (ExecutionTelemetry.validParent(parent)) return parent;
                }
            }
        } catch (RuntimeException ignored) {
            /* Observation/exporter availability must not gate admission. */
        }
        try {
            var values = request.getHeaders().get("traceparent");
            if (values != null
                    && values.size() == 1
                    && ExecutionTelemetry.validParent(values.getFirst())) return values.getFirst();
        } catch (RuntimeException ignored) {
        }
        return "";
    }
}
