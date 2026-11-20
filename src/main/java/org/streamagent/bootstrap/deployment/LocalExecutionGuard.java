package org.streamagent.bootstrap.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;

/** Local durable execution readiness after the source deployment was retired.
 * Business ownership belongs to trusted adapters, never to platform readiness.
 * Transactional authorization, budgets, leases and the activation floor remain authoritative.
 * This check performs no source-host I/O and is not a distributed HA fence.
 */
@Component("localExecution")
@ConditionalOnProperty(name="agent.local-execution.enabled",havingValue="true")
public final class LocalExecutionGuard implements HealthIndicator {
    private final JdbcTemplate db;
    private final long floor;
    // Retain the constructor signature for existing callers; source-probe is now optional/unused.
    public LocalExecutionGuard(JdbcTemplate db,ObjectMapper json,
            @Value("${agent.local-execution.source-probe:}") String probe,
            @Value("${agent.local-execution.admit-after}") long floor) {
        if (floor<1) throw new IllegalArgumentException("local execution activation floor must be configured");
        this.db=db;this.floor=floor;
    }
    public long floor(){return floor;}
    public void requireAdmission() {
        try {
            // Resolve the actual shared fencing schema without scanning business or Run rows.
            db.queryForList("SELECT session_id,connection_epoch FROM agent_session WHERE 1=0");
            db.queryForList("SELECT run_id,execution_epoch,lease_until FROM agent_run WHERE 1=0");
            db.queryForList("SELECT run_id,provider_id,subject_id,scope_key,authority_epoch FROM agent_run_admission WHERE 1=0");
            if (org.streamagent.infrastructure.persistence.DatabaseClock.now(db)<floor)
                throw new IllegalStateException("local activation is in the future");
        } catch(RuntimeException denied) {
            throw new ApiProblem(503,"LOCAL_EXECUTION_GUARD_UNAVAILABLE");
        }
    }
    @Override public Health health(){
        try{requireAdmission();return Health.up().withDetail("historical_runs_held",true)
                .withDetail("source_probe_enabled",false).withDetail("durable_global_ha_fence",false).build();}
        catch(RuntimeException failure){return Health.down().withDetail("reason","durable_execution_unavailable").build();}
    }
}
