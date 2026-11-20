package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.time.Instant;
import java.util.*;

/** Passive, bounded body maintenance. No lifecycle, execution, publication or history expiry calls.
 * Every decision uses a new source GET outside the transaction; audit records are never authority.
 * Same tenant/client admission gates as resource upload and task binding, at READ COMMITTED.
 */
@Component
@ConditionalOnProperty(name={"agent.api.enabled","agent.api.work-items-enabled","agent.api.review-business-enabled"}, havingValue="true")
public final class ClosedPrEvidenceRetention {
    public enum Reason { ELIGIBLE, ALREADY_RETIRED, DISABLED, BUSY, SCOPE, UNOWNED, MALFORMED,
        SOURCE_REQUIRED, SOURCE_UNAVAILABLE, SOURCE_INVALID, SOURCE_OPEN, HEAD_CHANGED, SOURCE_STALE, GRAPH_CHANGED,
        IMPORTED_OWNER, PUBLICATION_HOLD, PREPARATION, RECOVERY, ACTIVE_EVENT, ACTIVE_TASK,
        ACTIVE_WORK, ACTIVE_WORKFLOW, TOOL_INTENT, GENERIC_USAGE, PHYSICAL_CLEANUP, JOURNAL, NOT_DUE, OVERFLOW, FAILURE }
    public record Decision(String resourceId, Reason reason, int retired, int archives) {}
    private record Source(long number,String head,String state,long checkedAt) {}
    private record Graph(List<Map<String,Object>> events, String fingerprint) {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String CLIENT="repo-triage-development", REPO="apache/shenyu";
    private static final int LIMIT=4096;
    private static final long FRESH=30000, GRACE=3600000;
    private static final Set<String> TERMINAL=Set.of("COMPLETED","FAILED","CANCELLED");
    private static final Set<String> EVENTS=Set.of("DONE","FAILED","CANCELLED","SUPERSEDED","MERGED","STOPPED");
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ContextRetentionPolicies resourcePolicies=new ContextRetentionPolicies(List.of(),List.of());
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DurableStore clock;
    private final ReviewGitHub github;
    private final boolean enabled,dryRun;
    @Value("${agent.local-execution.enabled:false}") private boolean localExecution;
    @Value("${agent.review.github.origin:https://api.github.com}") private String githubOrigin="https://api.github.com";
    private final Map<String,String> cursors=new HashMap<>();

    public ClosedPrEvidenceRetention(JdbcTemplate db, TransactionTemplate transactions, DurableStore clock,
            ReviewGitHub github, @Value("${agent.api.context.closed-pr-retention-enabled:false}") boolean enabled,
            @Value("${agent.api.context.closed-pr-retention-dry-run:true}") boolean dryRun) {
        this.db=db; this.clock=clock; this.github=github; this.enabled=enabled; this.dryRun=dryRun;
        this.tx=new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public boolean enabled(){return enabled && localExecution && clock.executionFloor()>0;}
    public boolean dryRun(){return dryRun;}
    private static long n(Map<String,Object> r,String k){return r.get(k) instanceof Number v?v.longValue():0;}
    private static String s(Map<String,Object> r,String k){return Objects.toString(r.get(k),"");}
    private static final class Pin extends RuntimeException {
        final Reason reason; Pin(Reason reason){super(reason.name(),null,false,false);this.reason=reason;}
    }
    private static void require(boolean ok,Reason reason){if(!ok)throw new Pin(reason);}
    private List<Map<String,Object>> rows(String sql,Object...args){
        var result=db.queryForList(sql+" LIMIT "+(LIMIT+1),args).stream().map(r->{
            Map<String,Object> out=new TreeMap<>();r.forEach((k,v)->out.put(k.toLowerCase(Locale.ROOT),v));return out;
        }).toList();
        require(result.size()<=LIMIT,Reason.OVERFLOW);return result;
    }
    private boolean scope(ApiAccess.Principal p,Map<String,Object> r){
        return p.clientId().equals(r.get("client_id")) && p.businessTenant().equals(r.get("business_tenant"))
            && p.businessSubject().equals(r.get("business_subject"));
    }
    private static JsonNode parse(Object raw){try{return JSON.readTree((String)raw);}catch(Exception e){throw new Pin(Reason.MALFORMED);}}
    private static boolean mentions(JsonNode node,String id){
        if(node==null)return false;if(node.isTextual())return id.equals(node.textValue());
        for(var v:node)if(mentions(v,id))return true;return false;
    }
    private boolean upload(Map<String,Object> r,String key){
        String tenant=s(r,"business_tenant"),subject=s(r,"business_subject"),value="context.upload\n"+key;
        if(!tenant.isEmpty())value="business-scope-v1\n"+tenant.length()+":"+tenant+subject.length()+":"+subject+"\n"+value;
        return ApiAccess.hash(value).equals(r.get("idempotency_hash"));
    }
    private void ref(JsonNode ref,Map<String,Object> r){
        try{new ContextResources.Ref(ref.path("resource_id").textValue(),ref.path("revision").longValue(),ref.path("sha256").textValue());}
        catch(RuntimeException e){throw new Pin(Reason.MALFORMED);}
        if(s(r,"resource_id").equals(ref.path("resource_id").asText()))
            require(n(r,"revision")==ref.path("revision").asLong() && r.get("sha256").equals(ref.path("sha256").asText()),Reason.MALFORMED);
    }
    /** All owners, including cross-scope and half-prepared deterministic upload keys. */
    private Graph graph(Map<String,Object> r){
        String id=s(r,"resource_id");var owners=new ArrayList<Map<String,Object>>();
        for(var e:rows("SELECT e.event_id,e.scope_key,e.repository,e.item_number,e.kind,e.head_sha,e.base_sha,e.source,e.state,e.work_id,e.task_id,e.import_id,e.lease_until,e.created_at,e.updated_at,p.client_id,p.business_tenant,p.business_subject,v.refs_json,v.comparison_json,CASE WHEN e.snapshot_json LIKE ? THEN 1 ELSE 0 END AS snapshot_edge FROM agent_review_event e LEFT JOIN agent_review_repository p ON p.scope_key=e.scope_key AND p.repository=e.repository LEFT JOIN agent_review_evidence v ON v.event_id=e.event_id ORDER BY e.event_id","%"+id+"%")){
            boolean edge=n(e,"snapshot_edge")>0;
            if(e.get("refs_json")!=null){
                JsonNode refs=parse(e.get("refs_json"));require(refs!=null && refs.isArray(),Reason.MALFORMED);
                for(var ref:refs){ref(ref,r);edge |= id.equals(ref.path("resource_id").asText());}
                JsonNode comparison=parse(e.get("comparison_json"));require(comparison!=null && comparison.isObject(),Reason.MALFORMED);
                edge |= mentions(comparison,id);
            }
            String event=s(e,"event_id");
            edge |= upload(r,"review-evidence:"+event);
            for(String field:List.of("base_sha","head_sha"))edge |= upload(r,"resource.snapshot."+ApiAccess.hash("review-resource:"+event+":"+field));
            edge |= !rows("SELECT event_id FROM agent_review_resource_archive WHERE event_id=? AND resource_id=?",event,id).isEmpty();
            if(edge)owners.add(e);
        }
        require(!owners.isEmpty(),Reason.UNOWNED);
        require(rows("SELECT v.event_id FROM agent_review_evidence v LEFT JOIN agent_review_event e ON e.event_id=v.event_id WHERE e.event_id IS NULL AND (v.refs_json LIKE ? OR v.comparison_json LIKE ?)","%"+id+"%","%"+id+"%").isEmpty(),Reason.UNOWNED);
        for(var a:rows("SELECT event_id FROM agent_review_resource_archive WHERE resource_id=?",id))
            require(owners.stream().anyMatch(e->e.get("event_id").equals(a.get("event_id"))),Reason.UNOWNED);
        try{return new Graph(owners,ApiAccess.hash(JSON.writeValueAsString(owners)));}catch(Exception e){throw new Pin(Reason.MALFORMED);}
    }
    private void configured(ApiAccess.Principal p,String repo){
        require(CLIENT.equals(p.clientId()) && REPO.equals(repo) && "https://api.github.com".equals(githubOrigin),Reason.SCOPE);
        var configs=rows("SELECT * FROM agent_review_repository WHERE scope_key=? AND repository=?",ReviewStore.scope(p),repo);
        require(configs.size()==1 && scope(p,configs.getFirst()) && Boolean.TRUE.equals(configs.getFirst().get("enabled")),Reason.SCOPE);
        var consumers=rows("SELECT * FROM agent_review_consumer WHERE repository=?",repo);
        require(consumers.size()==1 && "JAVA".equals(consumers.getFirst().get("owner")) && ReviewStore.scope(p).equals(consumers.getFirst().get("scope_key")),Reason.SCOPE);
    }
    private Source observe(String repo,long number){
        long started=clock.now();JsonNode live;
        try{live=github.get("/repos/"+repo+"/pulls/"+number);}catch(RuntimeException unavailable){throw new Pin(Reason.SOURCE_UNAVAILABLE);}
        long at=clock.now();require(at>=started && at-started<=FRESH,Reason.SOURCE_STALE);
        require(live!=null && live.isObject() && live.path("number").isIntegralNumber() && live.path("number").asLong()==number
            && live.path("base").path("repo").path("full_name").isTextual()
            && repo.equals(live.path("base").path("repo").path("full_name").asText().toLowerCase(Locale.ROOT))
            && live.path("head").path("sha").isTextual() && live.path("head").path("sha").asText().matches("[a-f0-9]{40}|[a-f0-9]{64}")
            && live.path("state").isTextual() && Set.of("open","closed").contains(live.path("state").asText())
            && live.path("merged").isBoolean() && live.has("merged_at") && live.has("closed_at"),Reason.SOURCE_INVALID);
        if("open".equals(live.path("state").asText())){
            require(!live.path("merged").asBoolean() && live.path("merged_at").isNull(),Reason.SOURCE_INVALID);
            throw new Pin(Reason.SOURCE_OPEN);
        }
        require(timestamp(live.path("closed_at"),at),Reason.SOURCE_INVALID);
        boolean merged=live.path("merged").asBoolean();
        require(merged?timestamp(live.path("merged_at"),at):live.path("merged_at").isNull(),Reason.SOURCE_INVALID);
        return new Source(number,live.path("head").path("sha").asText(),merged?"MERGED":"CLOSED",at);
    }
    private static boolean timestamp(JsonNode value,long at){
        try{long t=Instant.parse(value.textValue()).toEpochMilli();return t>0 && t<=at;}catch(Exception invalid){return false;}
    }
    /** Public for the origin's bounded standalone helper; not exposed through an HTTP route. */
    public Decision inspect(ApiAccess.Principal p,String repo,String id){
        if(!enabled())return new Decision(id,Reason.DISABLED,0,0);
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("fresh source observation required outside transaction");
        try{
            configured(p,repo);
            var resources=rows("SELECT * FROM agent_api_context_resource WHERE resource_id=?",id);
            require(resources.size()==1 && scope(p,resources.getFirst()),Reason.SCOPE);
            var r=resources.getFirst();var before=graph(r);
            var metadata=Objects.requireNonNull(tx.execute(status->retire(p,repo,id,before,null)));
            if(metadata.reason()!=Reason.SOURCE_REQUIRED)return metadata;
            var sources=new TreeMap<Long,Source>();
            require(before.events.size()<=16,Reason.OVERFLOW);
            for(var e:before.events){require(scope(p,e) && repo.equals(e.get("repository")) && ReviewStore.scope(p).equals(e.get("scope_key")) && "PR".equals(e.get("kind")),Reason.SCOPE);
                long number=n(e,"item_number");require(number>0 && number<=Integer.MAX_VALUE,Reason.MALFORMED);
                if(!sources.containsKey(number)){require(sources.size()<4,Reason.OVERFLOW);sources.put(number,observe(repo,number));}}
            require(sources.size()<=4,Reason.OVERFLOW);
            return Objects.requireNonNull(tx.execute(status->retire(p,repo,id,before,sources)));
        }catch(Pin pin){return new Decision(id,pin.reason,0,0);}catch(RuntimeException failure){return new Decision(id,Reason.FAILURE,0,0);}
    }
    /** Metadata-only diagnostic. SOURCE_REQUIRED means no closure proof has been requested. */
    public Decision diagnose(ApiAccess.Principal p,String repo,String id){
        if(!enabled())return new Decision(id,Reason.DISABLED,0,0);
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("fresh diagnostic transaction required");
        try{configured(p,repo);var found=rows("SELECT * FROM agent_api_context_resource WHERE resource_id=?",id);
            require(found.size()==1 && scope(p,found.getFirst()),Reason.SCOPE);var before=graph(found.getFirst());
            return Objects.requireNonNull(tx.execute(status->retire(p,repo,id,before,null)));
        }catch(Pin pin){return new Decision(id,pin.reason,0,0);}catch(RuntimeException failure){return new Decision(id,Reason.FAILURE,0,0);}
    }
    private Decision retire(ApiAccess.Principal p,String repo,String id,Graph before,Map<Long,Source> sources){
        require(!rowsLock("SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=? FOR UPDATE SKIP LOCKED",ApiAccess.tenant(p.clientId())).isEmpty(),Reason.BUSY);
        require(!rowsLock("SELECT client_id FROM agent_api_client WHERE client_id=? AND enabled=TRUE FOR UPDATE SKIP LOCKED",p.clientId()).isEmpty(),Reason.BUSY);
        var keys=rowsLock("SELECT key_id FROM agent_api_key WHERE key_id=? AND client_id=? AND revoked=FALSE AND expires_at>? FOR UPDATE SKIP LOCKED",p.keyId(),p.clientId(),clock.now());
        require(keys.size()==1,Reason.SCOPE);
        require(!rowsLock("SELECT repository FROM agent_review_consumer WHERE repository=? FOR UPDATE SKIP LOCKED",repo).isEmpty(),Reason.BUSY);
        var found=rowsLock("SELECT * FROM agent_api_context_resource WHERE resource_id=? FOR UPDATE SKIP LOCKED",id);
        require(found.size()==1,Reason.BUSY);var r=found.getFirst();configured(p,repo);
        require(scope(p,r) && ApiAccess.hash(p.businessTenant()).equals(r.get("tenant_hash")) && ApiAccess.hash(p.businessSubject()).equals(r.get("subject_hash")),Reason.SCOPE);
        var graph=graph(r);require(graph.fingerprint.equals(before.fingerprint),Reason.GRAPH_CHANGED);
        long at=clock.now(),latest=n(r,"created_at"),grace=GRACE;
        var extra=ContextResourceReferences.retirementProof(db,resourcePolicies,r,at,0);
        require(extra.blocked()==0,Reason.GENERIC_USAGE);
        latest=Math.max(latest,extra.latest());
        if(extra.refs()>0){
            var policy=resourcePolicies.policy(p.clientId());
            require(policy!=null && policy.window(extra)>0,Reason.GENERIC_USAGE);
            grace=Math.max(grace,policy.window(extra));
        }
        if(sources!=null)for(var source:sources.values())require(at>=source.checkedAt && at-source.checkedAt<=FRESH,Reason.SOURCE_STALE);
        var checkedTasks=new HashSet<String>();var checkedWork=new HashSet<String>();var checkedEvents=new HashSet<String>();
        for(var owner:graph.events){
            for(var e:rows("SELECT e.*,p.client_id,p.business_tenant,p.business_subject FROM agent_review_event e LEFT JOIN agent_review_repository p ON p.scope_key=e.scope_key AND p.repository=e.repository WHERE e.repository=? AND e.item_number=?",repo,owner.get("item_number"))){
                if(!checkedEvents.add(s(e,"event_id")))continue;
                require(scope(p,e) && ReviewStore.scope(p).equals(e.get("scope_key")),Reason.SCOPE);
                require(e.get("import_id")==null,Reason.IMPORTED_OWNER);
                require("PR".equals(e.get("kind")) && Set.of("GITHUB","WAKEUP").contains(e.get("source")),Reason.MALFORMED);
                if(sources!=null){var source=sources.get(n(e,"item_number"));require(source!=null && source.head.equals(e.get("head_sha")),Reason.HEAD_CHANGED);}
                require(n(e,"lease_until")<=at,Reason.ACTIVE_EVENT);
                require(EVENTS.contains(s(e,"state")) || ("RUNNING".equals(e.get("state")) && e.get("task_id")!=null),Reason.ACTIVE_EVENT);
                String event=s(e,"event_id");
                require(rows("SELECT delivery_id FROM agent_review_delivery WHERE repository=? AND item_number=? AND (state<>'PUBLISHED' OR delivery_id IN (SELECT delivery_id FROM agent_review_delivery_hold))",repo,e.get("item_number")).isEmpty(),Reason.PUBLICATION_HOLD);
                require(rows("SELECT event_id FROM agent_review_preparation_failure WHERE event_id=? AND status<>'RESOLVED'",event).isEmpty(),Reason.PREPARATION);
                require(rows("SELECT event_id FROM agent_review_recovery WHERE event_id=? AND status<>'RESOLVED'",event).isEmpty(),Reason.RECOVERY);
                require(rows("SELECT event_id FROM agent_review_followup WHERE event_id=? AND state NOT IN ('NOT_NEEDED','DEADLINE_LIMITED','SUPERSEDED','CI_REFRESHED','SOURCE_CLOSED','CANCELLED')",event).isEmpty(),Reason.ACTIVE_WORK);
                if(e.get("task_id")!=null)latest=Math.max(latest,task(p,s(e,"task_id"),at,checkedTasks,checkedWork,sources));
                else require(!Set.of("RUNNING","DONE","FAILED").contains(s(e,"state")),Reason.UNOWNED);
                for(var x:rows("SELECT task_id FROM agent_review_execution WHERE event_id=?",event))latest=Math.max(latest,task(p,s(x,"task_id"),at,checkedTasks,checkedWork,sources));
                if(e.get("work_id")!=null)work(p,s(e,"work_id"),at,checkedTasks,checkedWork,sources);
                latest=Math.max(latest,n(e,"updated_at"));
            }
        }
        // Every direct/shared task and workflow dependency must independently be quiescent.
        for(var b:rows("SELECT * FROM agent_api_task_context WHERE resource_id=?",id)){
            require(n(b,"revision")==n(r,"revision") && b.get("sha256").equals(r.get("sha256")),Reason.MALFORMED);
            latest=Math.max(latest,task(p,s(b,"task_id"),at,checkedTasks,checkedWork,sources));
        }
        for(var c:rows("SELECT run_id FROM agent_run_context WHERE provenance LIKE ?","%"+id+"%"))
            require(!rows("SELECT t.task_id FROM agent_api_task t JOIN agent_api_task_context b ON b.task_id=t.task_id WHERE t.run_id=? AND b.resource_id=?",c.get("run_id"),id).isEmpty(),Reason.UNOWNED);
        for(var b:rows("SELECT * FROM agent_api_workflow_context WHERE resource_id=?",id)){
            require(n(b,"revision")==n(r,"revision") && b.get("sha256").equals(r.get("sha256")),Reason.MALFORMED);workflow(p,s(b,"workflow_id"),at);
        }
        for(var w:rows("SELECT workflow_id FROM agent_api_workflow WHERE plan_json LIKE ? OR execution_input_json LIKE ?","%"+id+"%","%"+id+"%"))workflow(p,s(w,"workflow_id"),at);
        for(var snapshot:rows("SELECT * FROM agent_resource_snapshot WHERE resource_id=?",id))
            require(p.clientId().equals(snapshot.get("client_id")) && "git".equals(snapshot.get("source_kind"))
                && s(snapshot,"source_fingerprint").matches("[a-f0-9]{64}")
                && graph.events.stream().anyMatch(e->s(snapshot,"source_version").equals(e.get("head_sha")) || s(snapshot,"source_version").equals(e.get("base_sha"))),Reason.MALFORMED);
        var archives=rows("SELECT * FROM agent_review_resource_archive WHERE resource_id=? ORDER BY event_id",id);
        for(var a:archives){
            require(n(a,"revision")==n(r,"revision") && a.get("sha256").equals(r.get("sha256")),Reason.MALFORMED);
            if(!s(a,"body").isEmpty())require(ApiAccess.hash(s(a,"body")).equals(a.get("sha256")),Reason.MALFORMED);
            latest=Math.max(latest,n(a,"archived_at"));
        }
        boolean body=r.get("body")!=null;
        if(body)require(ApiAccess.hash(s(r,"body")).equals(r.get("sha256")),Reason.MALFORMED);int archiveCount=(int)archives.stream().filter(a->!s(a,"body").isEmpty()).count();
        if(!body && archiveCount==0)return new Decision(id,Reason.ALREADY_RETIRED,0,0);
        require(latest>0 && latest<=at && at-latest>=grace,Reason.NOT_DUE);
        if(sources==null)return new Decision(id,Reason.SOURCE_REQUIRED,0,0);
        if(dryRun)return new Decision(id,Reason.ELIGIBLE,0,0);
        // Keep all identities, lengths, hashes, revisions, results, failures and receipt rows.
        // NOT NULL archive body uses empty sentinel + the separate immutable audit, not deletion.
        if(body)db.update("UPDATE agent_api_context_resource SET body=NULL,online_retained=FALSE,purged_at=?,next_cleanup_at=?,deleted_at=CASE WHEN deleted_at=0 THEN ? ELSE deleted_at END WHERE resource_id=? AND body IS NOT NULL",at,Long.MAX_VALUE,at,id);
        for(var a:archives)if(!s(a,"body").isEmpty())db.update("UPDATE agent_review_resource_archive SET body='' WHERE event_id=? AND resource_id=?",a.get("event_id"),id);
        var detail=new TreeMap<String,Object>();detail.put("version",1);detail.put("resource_id",id);detail.put("revision",r.get("revision"));detail.put("sha256",r.get("sha256"));detail.put("graph_sha256",graph.fingerprint);detail.put("context_body",body);detail.put("archive_bodies",archiveCount);
        detail.put("sources",sources.values().stream().map(v->Map.of("repository",repo,"number",v.number,"head_sha",v.head,"state",v.state,"checked_at",v.checkedAt)).toList());
        try{String encoded=JSON.writeValueAsString(detail);require(encoded.length()<=4096,Reason.OVERFLOW);
            db.update("INSERT INTO agent_review_audit VALUES(?,?,?,?,?,?,?)",UUID.randomUUID().toString(),ReviewStore.scope(p),p.keyId(),"CLOSED_PR_BODY_RETIRED",id,encoded,at);
        }catch(Pin pin){throw pin;}catch(Exception failure){throw new IllegalStateException("retirement audit failed");}
        return new Decision(id,Reason.ELIGIBLE,body?1:0,archiveCount);
    }
    private List<Map<String,Object>> rowsLock(String sql,Object...args){
        return db.queryForList(sql,args).stream().map(r->{Map<String,Object> out=new TreeMap<>();r.forEach((k,v)->out.put(k.toLowerCase(Locale.ROOT),v));return out;}).toList();
    }
    private long task(ApiAccess.Principal p,String id,long at,Set<String> tasks,Set<String> works,Map<Long,Source> sources){
        var found=rows("SELECT t.*,r.status AS run_status,r.finished_at,r.lease_until,r.session_id AS run_session,r.owner_id,r.execution_epoch FROM agent_api_task t LEFT JOIN agent_run r ON r.run_id=t.run_id WHERE t.task_id=?",id);
        require(found.size()==1,Reason.UNOWNED);var t=found.getFirst();
        require(p.clientId().equals(t.get("client_id")),Reason.SCOPE);
        require(t.get("run_id")!=null && t.get("session_id").equals(t.get("run_session")),Reason.UNOWNED);
        var scopes=rows("SELECT * FROM agent_api_session_scope WHERE session_id=?",t.get("session_id"));
        require(scopes.isEmpty()?p.businessTenant().isEmpty() && p.businessSubject().isEmpty():scopes.size()==1 && scope(p,scopes.getFirst()),Reason.SCOPE);
        require(TERMINAL.contains(s(t,"run_status")) && n(t,"finished_at")>0 && n(t,"finished_at")<=at && n(t,"lease_until")<=at,Reason.ACTIVE_TASK);
        if(!tasks.add(id))return n(t,"finished_at");String run=s(t,"run_id");
        require(rows("SELECT call_id FROM agent_tool_permit WHERE run_id=?",run).isEmpty() && rows("SELECT call_id FROM agent_model_permit WHERE run_id=?",run).isEmpty(),Reason.JOURNAL);
        require(rows("SELECT run_id FROM agent_run_attempt WHERE run_id=? AND (finished_at<=0 OR finished_at>? OR owner_id='' OR status NOT IN ('COMPLETED','FAILED','CANCELLED'))",run,at).isEmpty(),Reason.JOURNAL);
        require(rows("SELECT run_id FROM agent_result_repair WHERE run_id=? AND (finished_at<=0 OR status NOT IN ('COMPLETED','FAILED','CANCELLED'))",run).isEmpty(),Reason.JOURNAL);
        require(rows("SELECT operation_id FROM agent_delivery_tool_call WHERE task_id=? AND status<>'COMPLETED'",id).isEmpty(),Reason.TOOL_INTENT);
        require(rows("SELECT call_id FROM agent_tool_call WHERE run_id=? AND status NOT IN ('COMPLETED','FAILED','CANCELLED','REJECTED')",run).isEmpty(),Reason.TOOL_INTENT);
        var physicalRows=rows("SELECT * FROM agent_sandbox_execution WHERE run_id=?",run);
        JsonNode definition=parse(t.get("definition_json"));require(definition!=null && definition.isObject(),Reason.MALFORMED);
        var engine=definition.path("engine");
        if(!engine.isMissingNode() && !engine.isNull()){
            require(engine.isObject() && engine.path("id").isTextual(),Reason.MALFORMED);
            if(!"native".equals(engine.path("id").asText()))require(!physicalRows.isEmpty(),Reason.PHYSICAL_CLEANUP);
        }
        if(n(t,"execution_epoch")>0)require(!rows("SELECT run_id FROM agent_run_attempt WHERE run_id=? AND execution_epoch=? AND owner_id=? AND finished_at>0 AND status IN ('COMPLETED','FAILED','CANCELLED')",run,t.get("execution_epoch"),t.get("owner_id")).isEmpty(),Reason.JOURNAL);
        for(var physical:physicalRows){
            require("CLEANED".equals(physical.get("status")) && t.get("run_session").equals(physical.get("session_id"))
                && !s(physical,"owner_id").isBlank() && !s(physical,"backend_id").isBlank() && !s(physical,"container_name").isBlank()
                && n(physical,"execution_epoch")>0 && n(physical,"execution_epoch")<=n(t,"execution_epoch")
                && n(physical,"cleanup_lease_until")<=at && s(physical,"cleanup_error").isEmpty()
                && !s(physical,"cleanup_actor").isBlank() && !s(physical,"cleanup_reason").isBlank()
                && n(physical,"updated_at")>0 && n(physical,"updated_at")<=at,Reason.PHYSICAL_CLEANUP);
            require(!rows("SELECT run_id FROM agent_run_attempt WHERE run_id=? AND execution_epoch=? AND owner_id=? AND finished_at>0 AND status IN ('COMPLETED','FAILED','CANCELLED')",run,physical.get("execution_epoch"),physical.get("owner_id")).isEmpty(),Reason.PHYSICAL_CLEANUP);
        }
        for(var w:rows("SELECT work_id FROM agent_work_attempt WHERE task_id=? UNION SELECT work_id FROM agent_work_input WHERE task_id=?",id,id))work(p,s(w,"work_id"),at,tasks,works,sources);
        for(var w:rows("SELECT workflow_id FROM agent_api_workflow_node WHERE task_id=?",id))workflow(p,s(w,"workflow_id"),at);
        return n(t,"finished_at");
    }
    private void workflow(ApiAccess.Principal p,String id,long at){
        var found=rows("SELECT * FROM agent_api_workflow WHERE workflow_id=?",id);
        require(found.size()==1,Reason.UNOWNED);var w=found.getFirst();require(scope(p,w),Reason.SCOPE);
        require(Set.of("COMPLETED","FAILED","CANCELLED","EXPIRED").contains(s(w,"status")) && n(w,"finished_at")>0 && n(w,"finished_at")<=at,Reason.ACTIVE_WORKFLOW);
        require(rows("SELECT n.node_id FROM agent_api_workflow_node n LEFT JOIN agent_api_task t ON t.task_id=n.task_id LEFT JOIN agent_run r ON r.run_id=t.run_id WHERE n.workflow_id=? AND (n.status NOT IN ('COMPLETED','FAILED','CANCELLED','SKIPPED') OR (n.task_id IS NOT NULL AND (r.run_id IS NULL OR r.status NOT IN ('COMPLETED','FAILED','CANCELLED') OR r.finished_at<=0 OR r.lease_until>?)))",id,at).isEmpty(),Reason.ACTIVE_WORKFLOW);
    }
    private void work(ApiAccess.Principal p,String id,long at,Set<String> tasks,Set<String> works,Map<Long,Source> sources){
        if(!works.add(id))return;var found=rows("SELECT * FROM agent_work_item WHERE work_id=?",id);
        require(found.size()==1,Reason.UNOWNED);require(scope(p,found.getFirst()),Reason.SCOPE);
        require(Set.of("OPEN","ENDED").contains(s(found.getFirst(),"status")),Reason.ACTIVE_WORK);
        require(rows("SELECT attention_id FROM agent_work_attention WHERE work_id=? AND state NOT IN ('RESOLVED','CANCELLED')",id).isEmpty(),Reason.ACTIVE_WORK);
        require(rows("SELECT input_id FROM agent_work_input WHERE work_id=? AND state NOT IN ('PROCESSED','IGNORED')",id).isEmpty(),Reason.ACTIVE_WORK);
        require(rows("SELECT work_id FROM agent_work_recovery WHERE work_id=? AND status<>'RESOLVED'",id).isEmpty(),Reason.RECOVERY);
        require(rows("SELECT wakeup_id FROM agent_work_wakeup WHERE work_id=? AND status NOT IN ('CANCELLED','FIRED')",id).isEmpty(),Reason.ACTIVE_WORK);
        for(var a:rows("SELECT * FROM agent_work_attempt WHERE work_id=?",id)){
            require(!rows("SELECT report_id FROM agent_work_report WHERE work_id=? AND attempt_id=?",id,a.get("attempt_id")).isEmpty(),Reason.ACTIVE_WORK);
            task(p,s(a,"task_id"),at,tasks,works,sources);
        }
        // An unrelated/open source on a shared work item needs its own fresh proof; never guess.
        for(var e:rows("SELECT * FROM agent_review_event WHERE work_id=?",id)){
            var source=sources==null?null:sources.get(n(e,"item_number"));
            require(REPO.equals(e.get("repository")) && ReviewStore.scope(p).equals(e.get("scope_key"))
                && (sources==null || source!=null && source.head.equals(e.get("head_sha"))),Reason.ACTIVE_WORK);
        }
        // Sharing a WorkItem with another unresolved source always pins.
        for(var e:rows("SELECT event_id FROM agent_review_event WHERE work_id=? AND (repository<>? OR scope_key<>? OR state NOT IN ('DONE','FAILED','CANCELLED','SUPERSEDED','MERGED','STOPPED','RUNNING'))",id,REPO,ReviewStore.scope(p)))throw new Pin(Reason.ACTIVE_WORK);
    }
    /** Existing scoped schedule owns frequency/lease. No registration, new timer or intake. */
    public synchronized Map<String,Integer> maintain(ApiAccess.Principal p,String repo,Runnable lease){
        var counts=new TreeMap<String,Integer>();if(!enabled())return counts;
        try{
            configured(p,repo);String scope=ReviewStore.scope(p),cursor=cursors.getOrDefault(scope,"");
            var candidates=rowsLock("SELECT resource_id FROM agent_api_context_resource r WHERE r.client_id=? AND r.business_tenant=? AND r.business_subject=? AND r.resource_id>? AND (r.body IS NOT NULL OR EXISTS(SELECT 1 FROM agent_review_resource_archive a WHERE a.resource_id=r.resource_id AND a.body<>'')) ORDER BY r.resource_id LIMIT 4",p.clientId(),p.businessTenant(),p.businessSubject(),cursor);
            if(candidates.isEmpty()){cursors.remove(scope);return counts;}
            for(var r:candidates.subList(0,Math.min(4,candidates.size()))){lease.run();String id=s(r,"resource_id");cursors.put(scope,id);var result=inspect(p,repo,id);counts.merge(result.reason.name(),1,Integer::sum);}
        }catch(RuntimeException unavailable){counts.merge(Reason.FAILURE.name(),1,Integer::sum);}
        return counts;
    }
}
