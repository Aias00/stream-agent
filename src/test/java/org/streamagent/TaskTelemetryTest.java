package org.streamagent;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.infrastructure.observability.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskTelemetryTest {
    static final String PARENT="00-"+"a".repeat(32)+"-"+"b".repeat(16)+"-01";
    @Test void durableLinkContainsOnlyCorrelationAndUsesLatestQueueTransition()throws Exception {
        try(var f=new AgentTaskCommandsTest.Fixture("h2")) {
            String task=(String)f.submit("task-trace").get("id"),run=f.run(task);
            f.base.db.update("UPDATE agent_run SET trace_parent=?,input_text='PRIVATE_INPUT' WHERE run_id=?",PARENT,run);
            var telemetry=new TaskTelemetry(f.base.db,mock(ExecutionTelemetry.class));var link=telemetry.loadRun(run);
            assertEquals(PARENT,link.parent());assertEquals(task,link.attributes().get("api.task_id"));
            assertEquals("service-client",link.attributes().get("api.client_id"));assertEquals("2",link.attributes().get("api.protocol_version"));
            assertFalse(link.attributes().toString().contains("PRIVATE"));assertTrue(link.queuedAt()>=link.createdAt());
            assertThrows(UnsupportedOperationException.class,()->link.attributes().put("prompt","PRIVATE_INPUT"));
            var claimed=f.base.store.claim(run,"worker",60000);assertNotNull(claimed);
            f.base.store.complete(claimed,"{\"answer\":\"ok\"}");
            var state=telemetry.completionState(run,claimed.epoch());
            assertTrue(state.epochMatches());assertEquals("COMPLETED",state.runStatus());assertEquals("VALIDATED",state.resultValidation());
            assertFalse(telemetry.completionState(run,claimed.epoch()+1).epochMatches());
            assertNotNull(telemetry.outputPosition(run,claimed.epoch()));assertNull(telemetry.outputPosition(run,claimed.epoch()+1));
        }
    }
    @Test void observerAndLookupFailuresDegradeWithoutChangingTheCaller() {
        var db=mock(JdbcTemplate.class);var telemetry=mock(ExecutionTelemetry.class);var helper=new TaskTelemetry(db,telemetry);
        when(db.queryForList(anyString(),any(Object[].class))).thenThrow(new IllegalStateException("PRIVATE_DB_FAILURE"));
        when(telemetry.detached(anyString(),anyString(),anyMap())).thenThrow(new IllegalStateException("PRIVATE_EXPORT_FAILURE"));
        when(telemetry.context()).thenThrow(new IllegalStateException("PRIVATE_CONTEXT"));
        assertDoesNotThrow(()->{
            assertEquals("",helper.context());assertTrue(helper.loadRun("run").attributes().isEmpty());
            assertNull(helper.outputPosition("run",1));assertNull(helper.completionState("run",1));
            var observation=helper.start("agent.test",TaskTelemetry.emptyLink(PARENT));
            assertEquals(PARENT,observation.parent());observation.tag("status","success");observation.error(new Exception("PRIVATE_ERROR"));observation.cancelled();observation.close();
        });
    }
    @Test void historicalIntervalEndsAtDatabaseTimestampAndConcurrentCloseIsIdempotent()throws Exception {
        var tracer=mock(Tracer.class);var builder=mock(Span.Builder.class,RETURNS_SELF);var span=mock(Span.class);var context=mock(TraceContext.class);
        when(tracer.spanBuilder()).thenReturn(builder);when(builder.start()).thenReturn(span);when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("a".repeat(32));when(context.spanId()).thenReturn("b".repeat(16));
        var meters=new SimpleMeterRegistry();
        try(var executor=Executors.newFixedThreadPool(4)) {
            var telemetry=new ExecutionTelemetry(tracer,meters);long start=System.currentTimeMillis()-10000;
            var queue=telemetry.detachedAt("agent.task.queue","",Map.of(),start);
            var futures=new ArrayList<Future<?>>();for(int i=0;i<16;i++)futures.add(executor.submit(()->queue.closeAt(start+123)));
            for(var future:futures)future.get(5,TimeUnit.SECONDS);
            verify(span,times(1)).end(start+123,TimeUnit.MILLISECONDS);verify(span,never()).end();
            assertEquals(123,meters.get("agent.operation.duration").tag("operation","agent.task.queue").timer().totalTime(TimeUnit.MILLISECONDS),.001);
            queue.tag("late","ignored");queue.error("late_error");verify(span,never()).tag("late","ignored");verify(span,never()).tag("error.type","late_error");
        }finally{meters.close();}
    }
    @Test void metadataIsScopedImmutableAndNotInheritedByUnrelatedThreads()throws Exception {
        assertTrue(ExecutionTelemetry.correlation().isEmpty());var source=new HashMap<>(Map.of("api.task_id","outer"));
        try(var outer=ExecutionTelemetry.withCorrelation(source);var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            source.put("api.task_id","changed");assertEquals("outer",ExecutionTelemetry.correlation().get("api.task_id"));
            assertTrue(executor.submit(ExecutionTelemetry::correlation).get(5,TimeUnit.SECONDS).isEmpty());
            try(var inner=ExecutionTelemetry.withCorrelation(Map.of("api.task_id","inner"))){assertEquals("inner",ExecutionTelemetry.correlation().get("api.task_id"));}
            assertEquals("outer",ExecutionTelemetry.correlation().get("api.task_id"));
        }
        assertTrue(ExecutionTelemetry.correlation().isEmpty());
    }
}
