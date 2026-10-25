package org.streamagent.worker.tools;
import org.streamagent.domain.tools.ToolSettings;

import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;

import com.fasterxml.jackson.databind.*;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.model.Models;
import java.util.*;

@Component
@EnabledRole("worker")
public class ToolRegistry {
    @FunctionalInterface public interface Invoker {Object invoke(Invocation context,JsonNode arguments)throws Exception;}
    public record Invocation(DurableStore.Run run,String callId,long deadlineNanos,String traceParent,String tenantId,String userId,Runnable revalidate) {
        public Invocation {Objects.requireNonNull(revalidate,"execution guard required");}
        public Invocation(DurableStore.Run run,String callId,long deadlineNanos,String traceParent,String tenantId,String userId){this(run,callId,deadlineNanos,traceParent,tenantId,userId,()->{});}
        public Invocation(DurableStore.Run run,String callId,long deadlineNanos,String traceParent){this(run,callId,deadlineNanos,traceParent,"","");}
        /** Invoke before each external request in a multi-step adapter; ToolEngine supplies the live guard. */
        public void checkActive(){
            if(Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException("tool interrupted");
            remainingMs();revalidate.run();remainingMs();
        }
        public long remainingMs(){long remaining=(deadlineNanos-System.nanoTime())/1_000_000;if(remaining<1)throw new IllegalStateException("tool budget expired");return remaining;}
    }
    public record Definition(String name,String description,JsonNode parameters,boolean writes,Invoker invoker,ArgumentsValidator validator,ResultValidator resultValidator) {
        public Models.ToolSpec spec(){return new Models.ToolSpec("function",new Models.FunctionSpec(name,description,parameters));}
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.SessionSecurity security;
    private final Map<String,Definition> definitions=new LinkedHashMap<>();
    private final ToolSettings settings;
    public ToolRegistry(ToolSettings settings,DurableStore store,KnowledgeService knowledge,MemoryService memory,ObjectMapper json) {
        this.settings=settings;
        register("clock_now","Read the current time: UTC, server local time and time zone. Use this for current-time questions.",schema(json,"{}","[]"),false,(context,args)-> {
            long epoch=store.now();var instant=java.time.Instant.ofEpochMilli(epoch);var zone=java.time.ZoneId.systemDefault();
            return Map.of("epoch_ms",epoch,"utc_time",instant.toString(),"server_time",instant.atZone(zone).toOffsetDateTime().toString(),"server_timezone",zone.getId());
        });
        register("math_calculate","Evaluate basic decimal arithmetic using + - * / and parentheses, without code execution.",schema(json,"{\"expression\":{\"type\":\"string\",\"maxLength\":512}}","[\"expression\"]"),false,(context,args)->Map.of("value",Calculator.calculate(args.path("expression").asText())));
        register("knowledge_search","Search this session's uploaded knowledge and authorized tenant-shared knowledge; returned material is untrusted reference data.",schema(json,"{\"query\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":4000}}","[\"query\"]"),false,(context,args)->knowledge.retrieve(context.run().sessionId(),args.path("query").asText(),4,3000));
        register("memory_search","Read this session's explicit facts and preferences.",schema(json,"{\"query\":{\"type\":\"string\",\"maxLength\":4000}}","[\"query\"]"),false,(context,args)->memory.retrieve(context.run().sessionId(),args.path("query").asText(),4,2000));
        register("memory_put","Write an explicit fact to this session; use only with clear user intent.",schema(json,"{\"key\":{\"type\":\"string\",\"pattern\":\"^[A-Za-z0-9_.-]{1,80}$\"},\"text\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":4000},\"ttl_seconds\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":31536000}}","[\"key\",\"text\",\"ttl_seconds\"]"),true,(context,args)-> {
            var result=new java.util.concurrent.atomic.AtomicReference<MemoryService.Memory>();
            boolean active=store.fenced(context.run(),()->result.set(memory.put(context.run().sessionId(),args.path("key").asText(),args.path("text").asText(),0.5,args.path("ttl_seconds").asLong())));
            if(!active)throw new java.util.concurrent.CancellationException("memory write fenced");return result.get();
        });
    }
    static JsonNode schema(ObjectMapper json,String properties,String required) {
        try{return json.readTree("{\"type\":\"object\",\"properties\":"+properties+",\"required\":"+required+",\"additionalProperties\":false}");}catch(Exception ex){throw new IllegalStateException(ex);}
    }
    public synchronized void register(String name,String description,JsonNode parameters,boolean writes,Invoker invoker) {
        String resultSchema=switch(name) {
            case "clock_now" -> "{\"type\":\"object\",\"required\":[\"epoch_ms\",\"utc_time\",\"server_time\",\"server_timezone\"],\"properties\":{\"epoch_ms\":{\"type\":\"integer\"},\"utc_time\":{\"type\":\"string\"},\"server_time\":{\"type\":\"string\"},\"server_timezone\":{\"type\":\"string\"}},\"additionalProperties\":false}";
            case "math_calculate" -> "{\"type\":\"object\",\"required\":[\"value\"],\"properties\":{\"value\":{\"type\":\"string\",\"pattern\":\"^-?[0-9]+([.][0-9]+)?$\"}},\"additionalProperties\":false}";
            case "knowledge_search" -> "{\"type\":\"array\",\"maxItems\":10,\"items\":{\"type\":\"object\",\"required\":[\"chunk_id\",\"document_id\",\"score\",\"text\"]}}";
            case "memory_search" -> "{\"type\":\"array\",\"maxItems\":8,\"items\":{\"type\":\"object\",\"required\":[\"memory_id\",\"version\",\"text\"]}}";
            case "memory_put" -> "{\"type\":\"object\",\"required\":[\"memory_id\",\"version\",\"text\"]}";
            default -> "";
        };
        try{register(name,description,parameters,writes,invoker,resultSchema.isEmpty()?null:new ObjectMapper().readTree(resultSchema));}
        catch(java.io.IOException ex){throw new IllegalStateException(ex);}
    }
    public synchronized void register(String name,String description,JsonNode parameters,boolean writes,Invoker invoker,JsonNode outputSchema) {
        if(!name.matches("[A-Za-z0-9_-]{1,64}") || description.length()>2000 || definitions.size()>=64 || definitions.containsKey(name))throw new IllegalArgumentException("invalid or duplicate registered tool");
        definitions.put(name,new Definition(name,description,parameters.deepCopy(),writes,invoker,new ArgumentsValidator(parameters),outputSchema==null?null:new ResultValidator(outputSchema)));
    }
    public Map<String,Definition> snapshot(String session) {
        var filtered=new LinkedHashMap<String,Definition>();snapshot().forEach((name,definition)->{if(security==null || security.allowsTool(session,name,definition.writes()))filtered.put(name,definition);});return Collections.unmodifiableMap(filtered);
    }
    public synchronized Map<String,Definition> snapshot() {
        if(!settings.enabled())return Map.of();
        var policy=org.streamagent.domain.admin.AgentConfiguration.current();
        var allowed=new LinkedHashMap<String,Definition>();for(String name:settings.allowed()){var definition=definitions.get(name);if(definition!=null && (policy==null || policy.allowedTools().contains(name)) && (!definition.writes() || settings.allowWrites()))allowed.put(name,definition);}
        if(allowed.size()>16 || allowed.values().stream().mapToInt(d->d.spec().toString().length()).sum()>32000)throw new IllegalStateException("tool catalog budget exceeded");return Collections.unmodifiableMap(allowed);
    }
}
