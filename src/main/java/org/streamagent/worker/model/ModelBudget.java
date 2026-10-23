package org.streamagent.worker.model;
import org.streamagent.domain.model.ModelSettings;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.util.*;

/** Reserve before sending; provider usage is captured in memory and flushed only on the worker. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class ModelBudget {
    public static class Exceeded extends IllegalStateException {public Exceeded(String message){super(message);}}
    private static final ThreadLocal<Scope> CURRENT=new ThreadLocal<>();
    @org.springframework.beans.factory.annotation.Autowired(required=false) private io.micrometer.core.instrument.MeterRegistry meters;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.TenantGovernance governance;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.admin.AgentConfiguration configuration;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.SessionSecurity security;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ModelSettings settings;
    public ModelBudget(JdbcTemplate db,DurableStore store,ModelSettings settings){this.db=db;this.store=store;this.settings=settings;}
    public Scope open(DurableStore.Run run){
        if(CURRENT.get()!=null)throw new IllegalStateException("nested model budget scope");
        var permissions=security==null?null:security.openRunPermissions(run);
        org.streamagent.domain.admin.AgentConfiguration.Scope policy=null;
        try{policy=configuration==null?null:configuration.openForSession(run.sessionId());var scope=new Scope(run,policy,permissions);CURRENT.set(scope);return scope;}
        catch(RuntimeException ex){if(policy!=null)policy.close();if(permissions!=null)permissions.close();throw ex;}
    }
    public static Ticket reserve(int input,int output,String kind) {
        var scope=CURRENT.get();return scope==null?new Ticket(null):scope.reserve(input,output,kind);
    }
    public static final class Ticket {
        final String id;
        volatile Long input,output;
        Ticket(String id){this.id=id;}
        public void usage(JsonNode usage) {
            if(usage.path("prompt_tokens").isIntegralNumber() && usage.path("completion_tokens").isIntegralNumber() && usage.path("prompt_tokens").canConvertToLong() && usage.path("completion_tokens").canConvertToLong()) {
                long in=usage.path("prompt_tokens").asLong(),out=usage.path("completion_tokens").asLong();
                if(in>=0 && out>=0){input=in;output=out;}
            }
        }
    }
    public final class Scope implements AutoCloseable {
        final DurableStore.Run run;
        final org.streamagent.domain.admin.AgentConfiguration.Scope policy;
        final org.streamagent.domain.security.SessionSecurity.PermissionScope permissions;
        final int maxRunTokens;
        boolean closed;
        final List<Ticket> tickets=new ArrayList<>();
        Scope(DurableStore.Run run,org.streamagent.domain.admin.AgentConfiguration.Scope policy,org.streamagent.domain.security.SessionSecurity.PermissionScope permissions){this.run=run;this.policy=policy;this.permissions=permissions;var current=org.streamagent.domain.admin.AgentConfiguration.current();maxRunTokens=current==null?settings.getMaxRunTokens():current.maxRunTokens();}
        Ticket reserve(int input,int output,String kind) {
            var ticket=new Ticket(UUID.randomUUID().toString());
            java.util.function.Supplier<Boolean> reservation=()->store.fenced(run,()-> {
                Long used=db.queryForObject("SELECT COALESCE(SUM(reserved_tokens),0) FROM agent_model_usage WHERE run_id=?",Long.class,run.id());
                if(used+input+output>maxRunTokens)throw new Exceeded("run token reservation budget exceeded");
                if(governance!=null)governance.reserve(run.sessionId(),(long)input+output,store.now());
                db.update("INSERT INTO agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at) VALUES(?,?,?,?,?,?,?,?)",ticket.id,run.id(),run.sessionId(),run.epoch(),kind,input,input+output,store.now());
            });
            boolean active=governance==null?reservation.get():governance.session(run.sessionId(),reservation);
            if(!active)throw new java.util.concurrent.CancellationException("model budget fenced");
            if(meters!=null)meters.counter("agent.model.tokens","type","reserved","kind",kind).increment(input+output);
            tickets.add(ticket);return ticket;
        }
        public void flush() {
            for(var ticket:tickets)if(ticket.input!=null)db.update("UPDATE agent_model_usage SET actual_input_tokens=?,actual_output_tokens=? WHERE call_id=? AND run_id=?",ticket.input,ticket.output,ticket.id,run.id());
        }
        @Override public void close() {
            if(closed)return;closed=true;CURRENT.remove();if(policy!=null)policy.close();if(permissions!=null)permissions.close();flush();
            if(meters!=null)for(var ticket:tickets) {
                if(ticket.input==null)meters.counter("agent.model.usage.missing").increment();
                else {meters.counter("agent.model.tokens","type","actual_input","kind","all").increment(ticket.input);meters.counter("agent.model.tokens","type","actual_output","kind","all").increment(ticket.output);}
            }
        }
    }
}
