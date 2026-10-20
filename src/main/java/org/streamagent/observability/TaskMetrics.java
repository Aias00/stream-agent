package org.streamagent.observability;

import io.micrometer.core.instrument.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.*;

/** Durable aggregates are recomputed, never incremented on replay or cache reads. */
@Component
public class TaskMetrics {
    public static final Set<String> STATUSES=Set.of("CREATED","RUNNING","COMPLETED","FAILED","CANCELLED","RECOVERY_REQUIRED");
    private final JdbcTemplate db;
    private volatile Map<String,Long> counts=Map.of();
    private volatile long collectedAt, pendingOutbox, unreceived;
    public TaskMetrics(JdbcTemplate db,MeterRegistry meters) {
        this.db=db;
        for(String status:STATUSES)Gauge.builder("agent.tasks.persisted",this,v->counts.getOrDefault(status,0L)).tag("status",status).register(meters);
        Gauge.builder("agent.tasks.aggregate.timestamp",this,v->collectedAt/1000.0).register(meters);
        Gauge.builder("agent.outbox.pending",this,v->pendingOutbox).register(meters);
        Gauge.builder("agent.delivery.unreceived",this,v->unreceived).register(meters);
    }
    public Map<String,Object> summary(String session,long since,long until) {
        if(since<0 || until<=since)throw new IllegalArgumentException("invalid metrics time range");
        String filter="created_at>=? AND created_at<?"+(session==null?"":" AND session_id=?");
        Object[] args=session==null?new Object[]{since,until}:new Object[]{since,until,session};
        var rows=db.query("SELECT status,COUNT(*) AS tasks,SUM(text_characters) AS text_characters,SUM(audio_bytes) AS audio_bytes,"+
            "SUM(CASE WHEN started_at>0 THEN started_at-created_at ELSE 0 END) AS queue_ms,"+
            "SUM(CASE WHEN started_at>0 THEN 1 ELSE 0 END) AS started_tasks,"+
            "SUM(CASE WHEN first_output_at>0 AND started_at>0 THEN first_output_at-started_at ELSE 0 END) AS first_output_ms,"+
            "SUM(CASE WHEN first_output_at>0 AND started_at>0 THEN 1 ELSE 0 END) AS first_output_tasks,"+
            "SUM(CASE WHEN finished_at>0 AND started_at>0 THEN finished_at-started_at ELSE 0 END) AS execution_ms,"+
            "SUM(CASE WHEN finished_at>0 AND started_at>0 THEN 1 ELSE 0 END) AS finished_tasks "+
            "FROM agent_run WHERE "+filter+" GROUP BY status ORDER BY status",(r,i)-> {
                var row=new LinkedHashMap<String,Object>();row.put("status",r.getString("status"));
                for(String name:List.of("tasks","text_characters","audio_bytes","queue_ms","started_tasks","first_output_ms","first_output_tasks","execution_ms","finished_tasks"))row.put(name,r.getLong(name));
                return row;
            },args);
        return Map.of("since",since,"until",until,"groups",rows,"source","durable_database","time_unit","milliseconds");
    }
    public List<Map<String,Object>> runs(String session) {
        return db.query("SELECT run_id,status,trace_parent,created_at,started_at,first_output_at,finished_at,text_characters,audio_bytes FROM agent_run WHERE session_id=? ORDER BY created_at DESC LIMIT 100",(r,i)-> {
            var row=new LinkedHashMap<String,Object>();
            for(String name:List.of("run_id","status","trace_parent"))row.put(name,r.getString(name));
            for(String name:List.of("created_at","started_at","first_output_at","finished_at","text_characters","audio_bytes"))row.put(name,r.getLong(name));return row;
        },session);
    }
    @Scheduled(fixedDelayString="${agent.metrics.refresh-ms:5000}") public void collect() {
        var next=new HashMap<String,Long>();
        db.query("SELECT status,COUNT(*) FROM agent_run GROUP BY status",r->{if(STATUSES.contains(r.getString(1)))next.put(r.getString(1),r.getLong(2));});
        pendingOutbox=db.queryForObject("SELECT COUNT(*) FROM agent_outbox WHERE published=0",Long.class);
        unreceived=db.queryForObject("SELECT COALESCE(SUM(server_seq-received_seq),0) FROM agent_session",Long.class);
        counts=Map.copyOf(next);collectedAt=System.currentTimeMillis();
    }
}
