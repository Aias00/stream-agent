package org.streamagent.worker.tools;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.domain.tools.ToolSettings;

import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import java.util.*;
import java.util.concurrent.CancellationException;

@Component
@EnabledRole("worker")
public class ToolEngine {
    public static class TransientFailure extends RuntimeException {public TransientFailure(){super("upstream temporarily unavailable");}}
    @org.springframework.beans.factory.annotation.Value("${agent.tools.max-retries:2}") private int maxRetries=2;
    @org.springframework.beans.factory.annotation.Value("${agent.tools.retry-backoff-ms:100}") private long backoffMs=100;
    @org.springframework.beans.factory.annotation.Value("${agent.tools.call-timeout-ms:8000}") private long callTimeoutMs=8000;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.springframework.core.env.Environment environment;
    @jakarta.annotation.PostConstruct void validateRetry(){if(callTimeoutMs<1 || callTimeoutMs>60000 || maxRetries<0 || maxRetries>5 || backoffMs<1 || backoffMs>2000)throw new IllegalArgumentException("invalid tool retry policy");}
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.SessionSecurity security;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.context.Skills skills;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private ToolRegistry registry;
    private final ToolLedger ledger;
    private final DurableStore store;
    private final ToolSettings settings;
    private final ExecutionTelemetry telemetry;
    private final ToolConcurrency concurrency;
    public ToolEngine(ToolLedger ledger,DurableStore store,ToolSettings settings,ExecutionTelemetry telemetry,ToolConcurrency concurrency){this.ledger=ledger;this.store=store;this.settings=settings;this.telemetry=telemetry;this.concurrency=concurrency;}
    public static boolean retryable(boolean writes,Exception failure,int attempt,int retries) {
        if(writes || attempt>retries || failure instanceof com.fasterxml.jackson.core.JsonProcessingException || failure instanceof java.nio.charset.CharacterCodingException)return false;
        if(failure instanceof ToolFailure f)return !f.uncertain() && Set.of("tool_capacity_exceeded","sandbox_busy","sandbox_backend_unavailable","upstream_unavailable").contains(f.code());
        return failure instanceof TransientFailure || failure instanceof java.io.IOException || failure instanceof java.util.concurrent.TimeoutException
            || failure instanceof org.springframework.web.reactive.function.client.WebClientRequestException
            || failure instanceof org.springframework.web.reactive.function.client.WebClientResponseException e && (e.getStatusCode().value()==429 || e.getStatusCode().is5xxServerError());
    }
    private void requireAllowed(String name,ToolRegistry.Definition definition,org.streamagent.domain.admin.AgentConfiguration.Configuration policy) {
        if(definition==null || !name.equals(definition.name()) || !settings.allowed().contains(name)
            || definition.writes() && !settings.allowWrites() || policy!=null && !policy.allowedTools().contains(name))
            throw new IllegalArgumentException("tool not allowed by deployment and agent policy");
    }
    private void checkInvocation(DurableStore.Run run,ToolRegistry.Definition definition,long deadline) {
        if(skills!=null)skills.checkActive(run.sessionId());
        if(Thread.currentThread().isInterrupted() || System.nanoTime()>=deadline)throw new CancellationException("tool execution deadline");
        requireAllowed(definition.name(),definition,org.streamagent.domain.admin.AgentConfiguration.current());
        if(registry!=null)registry.requireCurrent(run.sessionId(),definition);
        if(security!=null)security.requireTool(run.sessionId(),definition.name(),definition.writes());
        var processors=org.streamagent.domain.execution.ExecutionProcessors.current();
        if(processors!=null)processors.beforeTool(definition.name(),definition.writes());
        if(Thread.currentThread().isInterrupted() || System.nanoTime()>=deadline || !store.active(run))throw new CancellationException("tool execution no longer active");
    }
    public String execute(DurableStore.Run run,Models.ToolCall call,int ordinal,Map<String,ToolRegistry.Definition> available,long deadline,String traceParent) {
        if(!"function".equals(call.type()))throw new IllegalArgumentException("unsupported model tool type");
        var policy=org.streamagent.domain.admin.AgentConfiguration.current();
        int maxCalls=policy==null?settings.maxCalls():Math.min(settings.maxCalls(),policy.maxToolCalls());
        String tool=call.function().name();
        long timeout=environment==null?callTimeoutMs:environment.getProperty("agent.tools.timeouts."+tool+".timeout-ms",Long.class,callTimeoutMs);
        int configuredRetries=environment==null?maxRetries:environment.getProperty("agent.tools.timeouts."+tool+".max-retries",Integer.class,maxRetries);
        if(timeout<1 || timeout>60000 || configuredRetries<0 || configuredRetries>5)throw new IllegalArgumentException("invalid per-tool execution policy");
        int retries=policy==null?configuredRetries:Math.min(configuredRetries,policy.maxToolRetries());
        if(ordinal<1 || ordinal>maxCalls || !settings.enabled())throw new IllegalStateException("tool call budget exceeded");
        String name=call.function().name(),arguments=call.function().arguments();var definition=available.get(name);
        String schema=definition==null?"":definition.parameters().toString();
        // The ledger may return a previous result. Check live authorization and the frozen contract before reading it.
        if(registry!=null)registry.requireCurrent(run.sessionId(),definition);
        var started=ledger.start(run,ordinal,call.id(),name,arguments,definition!=null && definition.serviceScoped()?definition.contractHash():TextTerms.hash(schema),definition!=null && definition.writes());if(started.cached()) {
            requireAllowed(name,definition,policy);checkInvocation(run,definition,deadline);
            definition.validator().parse(arguments);return started.result();
        }
        try(var span=telemetry.detached("agent.tool.call",traceParent,Map.of("run.id",run.id(),"session.id",run.sessionId(),"execution.epoch",String.valueOf(run.epoch()),"tool.name",name,"tool.call_id",started.id(),"langfuse.observation.type","tool"))) {
            String result,status="COMPLETED",error="";boolean invoked=false;ToolRegistry.PolicyViolation policyFailure=null;
            try {
                requireAllowed(name,definition,policy);
                if(skills!=null)skills.checkActive(run.sessionId());
                if(!store.active(run) || System.nanoTime()>=deadline)throw new CancellationException("tool deadline or execution fence");
                var parsed=definition.validator().parse(arguments);
                Object value=null;int attempted=0;
                for(int attempt=1;;attempt++) {
                    if(!store.active(run) || System.nanoTime()>=deadline)throw new CancellationException("tool retry fenced or timed out");
                    long attemptDeadline=Math.min(deadline,System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeout));
                    checkInvocation(run,definition,deadline);
                    try(var permit=concurrency.acquire(run,started.id(),name,attemptDeadline)) {
                        // Database lock waits count against the budget. Recheck cancellation and authorization after admission.
                        if(!store.active(run) || System.nanoTime()>=attemptDeadline || Thread.currentThread().isInterrupted())throw new CancellationException("tool admission fenced or timed out");
                        checkInvocation(run,definition,attemptDeadline);
                        ledger.attempt(run,started.id(),++attempted);
                        var identity=security==null?null:security.identity(run.sessionId());
                        checkInvocation(run,definition,attemptDeadline);
                        invoked=true;value=definition.invoker().invoke(new ToolRegistry.Invocation(run,started.id(),attemptDeadline,span.parent(),identity==null?"":identity.tenant(),identity==null?"":identity.user(),()->checkInvocation(run,definition,attemptDeadline)),parsed);if(System.nanoTime()>=deadline)throw new ToolFailure("tool_deadline_exceeded",definition.writes());if(System.nanoTime()>=attemptDeadline)throw new java.util.concurrent.TimeoutException("tool attempt timed out");break;
                    }
                    catch(Exception failure) {
                        if((failure instanceof CancellationException || failure instanceof IllegalStateException && !(failure instanceof ToolRegistry.PolicyViolation)) && System.nanoTime()>=attemptDeadline && System.nanoTime()<deadline && !Thread.currentThread().isInterrupted() && store.active(run))failure=new java.util.concurrent.TimeoutException("tool attempt timed out");
                        if(!retryable(definition.writes(),failure,attempt,retries))throw failure;
                        telemetry.event("agent.tool.retry","scheduled");
                        long delay=Math.min(2000,backoffMs*(1L<<(attempt-1)));
                        delay=java.util.concurrent.ThreadLocalRandom.current().nextLong(Math.max(1,delay/2),delay+1);
                        long until=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(delay);
                        if(until>=deadline)throw failure;
                        while(System.nanoTime()<until) {
                            if(!store.active(run))throw new CancellationException("tool retry fenced");
                            java.util.concurrent.locks.LockSupport.parkNanos(Math.min(20_000_000,until-System.nanoTime()));
                        }
                    }
                }
                if(!store.active(run))throw new CancellationException("tool result fenced");
                if(value==null)throw new IllegalArgumentException("empty tool result");
                var resultJson=new com.fasterxml.jackson.databind.ObjectMapper();
                if(definition.resultValidator()!=null)definition.resultValidator().validate(value,resultJson,settings.maxResultCharacters());
                else ResultValidator.depth(resultJson.valueToTree(value),0);
                result=store.json(Map.of("ok",true,"value",value));
                if(TextTerms.characters(result)>settings.maxResultCharacters())throw new IllegalArgumentException("tool result budget exceeded");
                if(System.nanoTime()>=deadline)throw new ToolFailure("tool_deadline_exceeded",definition.writes() && invoked);
                if(security!=null)security.requireTool(run.sessionId(),name,definition.writes());
                if(registry!=null)registry.requireCurrent(run.sessionId(),definition);
                if(skills!=null)skills.checkActive(run.sessionId());
                if(System.nanoTime()>=deadline)throw new ToolFailure("tool_deadline_exceeded",definition.writes() && invoked);
            }catch(CancellationException ex){span.cancelled();throw ex;}
            catch(Exception ex) {
                if(ex instanceof ToolRegistry.PolicyViolation violation)policyFailure=violation;
                error=ex instanceof java.util.concurrent.TimeoutException || ex instanceof java.net.http.HttpTimeoutException?"tool_timeout":ex instanceof DurableStore.ProtocolException?"tool_permission_denied":ex instanceof ToolFailure failure?failure.code():ex instanceof IllegalArgumentException?"invalid_or_disallowed_tool":"tool_execution_failed";
                boolean uncertain=ex instanceof ToolFailure failure?failure.uncertain():definition!=null && definition.writes() && invoked;
                status=uncertain?"UNKNOWN":"FAILED";
                result=store.json(Map.of("ok",false,"error",error,"outcome_uncertain",status.equals("UNKNOWN")));span.error(error);
            }
            ledger.finish(run,started.id(),status,result,error);
            span.tag("tool.status",status);
            if(status.equals("UNKNOWN"))throw new ToolLedger.UncertainOutcome();
            if(policyFailure!=null)throw policyFailure;
            return result;
        }
    }
}
