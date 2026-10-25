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
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.infrastructure.persistence.ModelUsageRetries usageRetries;
    private static final ThreadLocal<Scope> CURRENT=new ThreadLocal<>();
    static DurableStore.Run currentRun(){var scope=CURRENT.get();return scope==null?null:scope.run;}
    @org.springframework.beans.factory.annotation.Autowired(required=false) private io.micrometer.core.instrument.MeterRegistry meters;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.TenantGovernance governance;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.admin.AgentConfiguration configuration;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.security.SessionSecurity security;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.domain.context.Skills skills;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ModelSettings settings;
    public ModelBudget(JdbcTemplate db,DurableStore store,ModelSettings settings){this.db=db;this.store=store;this.settings=settings;}
    public Scope open(DurableStore.Run run){
        if(CURRENT.get()!=null)throw new IllegalStateException("nested model budget scope");
        var permissions=security==null?null:security.openRunPermissions(run);
        org.streamagent.domain.admin.AgentConfiguration.Scope policy=null;
        org.streamagent.domain.context.Skills.Scope skillScope=null;
        try{policy=configuration==null?null:configuration.openForSession(run.sessionId());skillScope=skills==null?null:skills.open(run);var scope=new Scope(run,policy,permissions,skillScope);CURRENT.set(scope);return scope;}
        catch(RuntimeException ex){if(skillScope!=null)skillScope.close();if(policy!=null)policy.close();if(permissions!=null)permissions.close();throw ex;}
    }
    public static Ticket reserve(int input,int output,String kind) {
        if(input<0 || output<0 || (long)input+output>Integer.MAX_VALUE)throw new IllegalArgumentException("invalid model token reservation");
        var scope=CURRENT.get();return scope==null?new Ticket(null):scope.reserve(input,output,kind);
    }
    public record Usage(long input,long output){}
    public static final class Ticket {
        final String id;
        private volatile Usage reported;
        private Usage persisted;
        private boolean sealed;
        Ticket(String id){this.id=id;}
        public synchronized void usage(JsonNode usage) {
            if(sealed)return;
            if(usage.path("prompt_tokens").isIntegralNumber() && usage.path("completion_tokens").isIntegralNumber() && usage.path("prompt_tokens").canConvertToLong() && usage.path("completion_tokens").canConvertToLong()) {
                long in=usage.path("prompt_tokens").asLong(),out=usage.path("completion_tokens").asLong();
                if(in>=0 && out>=0)reported=new Usage(in,out);
            }
        }
        private synchronized void seal(){sealed=true;}
    }
    public final class Scope implements AutoCloseable {
        final DurableStore.Run run;
        final org.streamagent.domain.admin.AgentConfiguration.Scope policy;
        final org.streamagent.domain.security.SessionSecurity.PermissionScope permissions;
        final org.streamagent.domain.context.Skills.Scope skillScope;
        final int maxRunTokens;
        boolean closed,finished;
        final List<Ticket> tickets=new ArrayList<>();
        Scope(DurableStore.Run run,org.streamagent.domain.admin.AgentConfiguration.Scope policy,org.streamagent.domain.security.SessionSecurity.PermissionScope permissions,org.streamagent.domain.context.Skills.Scope skillScope){this.skillScope=skillScope;this.run=run;this.policy=policy;this.permissions=permissions;var current=org.streamagent.domain.admin.AgentConfiguration.current();maxRunTokens=current==null?settings.getMaxRunTokens():Math.min(settings.getMaxRunTokens(),current.maxRunTokens());}
        Ticket reserve(int input,int output,String kind) {
            if(closed || finished)throw new IllegalStateException("model budget already finalized");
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
        public void finish() {finished=true;for(var ticket:tickets)ticket.seal();flush();}
        public void flush() {
            if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("usage flush requires committed standalone writes");
            for(var ticket:tickets) {
                var usage=ticket.reported;
                if(usage!=null && !usage.equals(ticket.persisted)) {
                    db.update("UPDATE agent_model_usage SET actual_input_tokens=?,actual_output_tokens=? WHERE call_id=? AND run_id=?",usage.input(),usage.output(),ticket.id,run.id());
                    ticket.persisted=usage;
                }
            }
        }
        @Override public void close() {
            if(closed)return;closed=true;
            for(var ticket:tickets)ticket.seal();
            CURRENT.remove();
            RuntimeException failure=null;
            try{if(skillScope!=null)skillScope.close();}catch(RuntimeException ex){failure=ex;}
            try{if(policy!=null)policy.close();}catch(RuntimeException ex){if(failure==null)failure=ex;else failure.addSuppressed(ex);}
            try{if(permissions!=null)permissions.close();}catch(RuntimeException ex){if(failure==null)failure=ex;else failure.addSuppressed(ex);}
            try{flush();}catch(RuntimeException ex){
                if(meters!=null)meters.counter("agent.model.usage.persistence","outcome","write_error").increment();
                org.slf4j.LoggerFactory.getLogger(ModelBudget.class).warn("Usage persistence failed run_id={} error_detail={}",run.id(),org.streamagent.infrastructure.observability.FailureDiagnostics.describe(ex));
                for(var ticket:tickets) {
                    var usage=ticket.reported;
                    if(usage!=null && !usage.equals(ticket.persisted)) {
                        boolean deferred=usageRetries!=null && usageRetries.defer(ticket.id,run.id(),usage.input(),usage.output());
                        if(!deferred)org.slf4j.LoggerFactory.getLogger(ModelBudget.class).warn("Usage compensation unavailable run_id={} call_id={}",run.id(),ticket.id);
                    }
                }
                if(failure==null)failure=ex;else failure.addSuppressed(ex);
            }finally {
                // Provider reporting and persistence are separate facts, even when the database is unavailable.
                if(meters!=null)for(var ticket:tickets) {
                    var usage=ticket.reported;
                    if(usage==null)meters.counter("agent.model.usage.missing").increment();
                    else {meters.counter("agent.model.tokens","type","actual_input","kind","all").increment(usage.input());meters.counter("agent.model.tokens","type","actual_output","kind","all").increment(usage.output());}
                }
            }
            if(failure!=null)throw failure;
        }
    }
}
