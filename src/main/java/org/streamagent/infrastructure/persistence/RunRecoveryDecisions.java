package org.streamagent.infrastructure.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.execution.RecoveryDecisions.*;

import java.util.*;

/**
 * Same transaction and session lock as Run/attempt changes. This is evidence, never another queue.
 */
public final class RunRecoveryDecisions {
    private RunRecoveryDecisions() {}

    public static Effects effects(JdbcTemplate db, String run) {
        var rows =
                db.queryForList(
                        "SELECT status FROM agent_tool_call WHERE run_id=? AND is_write=1",
                        String.class,
                        run);
        if (rows.stream().anyMatch(s -> Set.of("STARTED", "UNKNOWN", "SUBMITTING").contains(s)))
            return Effects.UNKNOWN;
        return rows.contains("COMPLETED") ? Effects.COMPLETED : Effects.NONE;
    }

    /** Shared hard safety gate for explicit successor commands as well as automatic recovery. */
    public static boolean requiresReconciliation(JdbcTemplate db, String run) {
        return effects(db, run) != Effects.NONE
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run_recovery_decision WHERE run_id=?"
                                        + " AND (action='RECONCILE' OR"
                                        + " category='UNKNOWN_EXTERNAL_EFFECT')",
                                Integer.class,
                                run)
                        > 0;
    }

    /**
     * First decision per boundary/epoch wins; duplicate reports cannot replace the original code.
     */
    public static void record(
            JdbcTemplate db, DurableStore.Run run, Stage stage, Decision d, long at) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("recovery decisions require the Run transaction");
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run_recovery_decision WHERE run_id=? AND"
                                + " execution_epoch=? AND stage=?",
                        Integer.class,
                        run.id(),
                        run.epoch(),
                        stage.name())
                > 0) {
            // Repeated queue polling may extend the same wait. Never replace its original code,
            // or a terminal/attention decision, with a different report.
            if (stage == Stage.CLAIM && d.action() == Action.WAIT)
                db.update(
                        "UPDATE agent_run_recovery_decision SET next_retry_at=?,decided_at=? WHERE"
                            + " run_id=? AND execution_epoch=? AND stage=? AND action='WAIT' AND"
                            + " original_code=?",
                        d.nextRetryAt(),
                        at,
                        run.id(),
                        run.epoch(),
                        stage.name(),
                        d.failure().code());
            return;
        }
        db.update(
                "INSERT INTO"
                    + " agent_run_recovery_decision(run_id,execution_epoch,stage,original_code,category,reason,cause_class,code_location,action,retry_eligible,next_retry_at,terminal,attention,decided_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                run.id(),
                run.epoch(),
                stage.name(),
                d.failure().code(),
                d.failure().category().name(),
                d.failure().reason(),
                d.failure().causeClass(),
                d.failure().location(),
                d.action().name(),
                d.retryEligible(),
                d.nextRetryAt(),
                d.terminal(),
                d.attention(),
                at);
    }

    public static List<Map<String, Object>> read(JdbcTemplate db, String run, int limit) {
        if (limit < 1 || limit > 101) throw new IllegalArgumentException("invalid decision page");
        return db.queryForList(
                "SELECT"
                    + " run_id,execution_epoch,stage,original_code,category,reason,cause_class,code_location,action,retry_eligible,next_retry_at,terminal,attention,decided_at"
                    + " FROM agent_run_recovery_decision WHERE run_id=? ORDER BY execution_epoch"
                    + " DESC,decided_at DESC,stage LIMIT "
                        + limit,
                run);
    }
}
