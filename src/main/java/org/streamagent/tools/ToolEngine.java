package org.streamagent.tools;

import org.springframework.stereotype.Component;
import org.streamagent.deployment.EnabledRole;
import org.streamagent.durable.DurableStore;
import org.streamagent.model.Models;
import org.streamagent.context.TextTerms;
import org.streamagent.observability.ExecutionTelemetry;
import java.util.*;
import java.util.concurrent.CancellationException;

@Component
@EnabledRole("worker")
public class ToolEngine {
    public static class UncertainOutcome extends RuntimeException {public UncertainOutcome(){super("tool outcome uncertain; reconcile before retrying");}}
    private final ToolLedger ledger;
    private final DurableStore store;
    private final ToolSettings settings;
    private final ExecutionTelemetry telemetry;
    public ToolEngine(ToolLedger ledger,DurableStore store,ToolSettings settings,ExecutionTelemetry telemetry){this.ledger=ledger;this.store=store;this.settings=settings;this.telemetry=telemetry;}
    public String execute(DurableStore.Run run,Models.ToolCall call,int ordinal,Map<String,ToolRegistry.Definition> available,long deadline,String traceParent) {
        if(!"function".equals(call.type()))throw new IllegalArgumentException("unsupported model tool type");
        if(ordinal>settings.maxCalls() || !settings.enabled())throw new IllegalStateException("tool call budget exceeded");
        String name=call.function().name(),arguments=call.function().arguments();var definition=available.get(name);
        String schema=definition==null?"":definition.parameters().toString();
        var started=ledger.start(run,ordinal,call.id(),name,arguments,TextTerms.hash(schema),definition!=null && definition.writes());if(started.cached())return started.result();
        try(var span=telemetry.detached("agent.tool.call",traceParent,Map.of("run.id",run.id(),"session.id",run.sessionId(),"tool.name",name,"tool.call_id",started.id()))) {
            String result,status="COMPLETED",error="";boolean invoked=false;
            try {
                if(definition==null)throw new IllegalArgumentException("tool not allowed");
                if(!store.active(run) || System.nanoTime()>=deadline)throw new CancellationException("tool deadline or execution fence");
                var parsed=definition.validator().parse(arguments);
                invoked=true;Object value=definition.invoker().invoke(new ToolRegistry.Invocation(run,started.id(),deadline,span.parent()),parsed);
                if(!store.active(run))throw new CancellationException("tool result fenced");
                result=store.json(Map.of("ok",true,"value",value));
                if(TextTerms.characters(result)>settings.maxResultCharacters())throw new IllegalArgumentException("tool result budget exceeded");
            }catch(CancellationException ex){span.cancelled();throw ex;}
            catch(Exception ex) {
                error=ex instanceof ToolFailure failure?failure.code():ex instanceof IllegalArgumentException?"invalid_or_disallowed_tool":"tool_execution_failed";
                boolean uncertain=ex instanceof ToolFailure failure?failure.uncertain():definition!=null && definition.writes() && invoked;
                status=uncertain?"UNKNOWN":"FAILED";
                result=store.json(Map.of("ok",false,"error",error,"outcome_uncertain",status.equals("UNKNOWN")));span.error(error);
            }
            ledger.finish(run,started.id(),status,result,error);
            if(status.equals("UNKNOWN"))throw new UncertainOutcome();
            return result;
        }
    }
}
