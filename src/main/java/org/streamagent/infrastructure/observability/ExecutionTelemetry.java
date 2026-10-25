package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.*;
import io.micrometer.tracing.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Bounded metric dimensions; IDs belong only in spans and logs. Never records prompts or credentials. */
@Component
public class ExecutionTelemetry {
    private static final Logger LOG=LoggerFactory.getLogger(ExecutionTelemetry.class);
    private final Tracer tracer;
    private final MeterRegistry meters;
    public ExecutionTelemetry(Tracer tracer,MeterRegistry meters){this.tracer=tracer;this.meters=meters;}
    public Scope open(String operation,String parent,Map<String,String> attributes) {
        var builder=tracer.spanBuilder().name(operation);
        if(validParent(parent)) {
            var parts=parent.split("-");
            builder.setParent(tracer.traceContextBuilder().traceId(parts[1]).spanId(parts[2]).sampled((Integer.parseInt(parts[3],16)&1)==1).build());
        }
        attributes.forEach(builder::tag);
        return new Scope(operation,builder.start(),true,attributes,0);
    }
    public Scope detached(String operation,String parent,Map<String,String> attributes) {return detachedAt(operation,parent,attributes,System.currentTimeMillis());}
    public Scope detachedAt(String operation,String parent,Map<String,String> attributes,long startedAt) {
        var builder=tracer.spanBuilder().name(operation);
        if(validParent(parent)) {var parts=parent.split("-");builder.setParent(tracer.traceContextBuilder().traceId(parts[1]).spanId(parts[2]).sampled((Integer.parseInt(parts[3],16)&1)==1).build());}
        attributes.forEach(builder::tag);builder.startTimestamp(startedAt,TimeUnit.MILLISECONDS);return new Scope(operation,builder.start(),false,attributes,Math.max(0,System.currentTimeMillis()-startedAt));
    }
    public static boolean validParent(String value) {
        return value!=null && value.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
            && !value.substring(3,35).equals("0".repeat(32)) && !value.substring(36,52).equals("0".repeat(16));
    }
    public String context(){return context(tracer.currentSpan());}
    private String context(Span span) {
        if(span==null)return "";var c=span.context();
        return "00-"+c.traceId()+"-"+c.spanId()+"-"+(Boolean.TRUE.equals(c.sampled())?"01":"00");
    }
    public void event(String type,String outcome){meters.counter("agent.operations", "operation",type,"outcome",outcome).increment();}
    public void gauge(String name,java.util.function.ToDoubleFunction<Object> read,Object state){Gauge.builder(name,state,read).register(meters);}
    public final class Scope implements AutoCloseable {
        private final String operation;
        private final Span span;
        private final Tracer.SpanInScope scope;
        private final Map<String,String> attributes;
        private final long started;
        private String outcome="success";
        private Map<String,String> errorDetails=Map.of();
        private boolean ended;
        Scope(String operation,Span span,boolean attach,Map<String,String> attributes,long ageMs){this.started=System.nanoTime()-TimeUnit.MILLISECONDS.toNanos(ageMs);this.operation=operation;this.span=span;this.attributes=new java.util.HashMap<>(attributes);this.scope=attach?tracer.withSpan(span):()->{};}
        public String parent(){return context(span);}
        public String traceId(){return span.context().traceId();}
        public void tag(String name,String value){span.tag(name,value);attributes.put(name,value);}
        public void error(String category){outcome="error";span.tag("error.type",category);span.tag("langfuse.observation.level","ERROR");}
        public void error(String category,Throwable failure){error(category);errorDetails=FailureDiagnostics.describe(failure);errorDetails.forEach(span::tag);}
        public void cancelled(){outcome="cancelled";span.tag("langfuse.observation.level","WARNING");}
        @Override public void close(){
            if(ended)return;ended=true;
            try {
                span.tag("outcome",outcome);
                Timer.builder("agent.operation.duration").tags("operation",operation,"outcome",outcome).publishPercentileHistogram().register(meters).record(System.nanoTime()-started,TimeUnit.NANOSECONDS);
                event(operation,outcome);
                var entry=outcome.equals("error")?LOG.atWarn():LOG.atInfo();
                entry.log("operation={} outcome={} trace_id={} span_id={} duration_ms={} run_id={} session_id={} error_detail={}",operation,outcome,span.context().traceId(),span.context().spanId(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),attributes.getOrDefault("run.id",""),attributes.getOrDefault("session.id",""),errorDetails);
            }finally{scope.close();span.end();}
        }
    }
}
