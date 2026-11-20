package org.streamagent.domain.tools;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Durable ownership of physical resources, independent of the tool's business outcome. */
@Component
public class SandboxExecutions {
    public static final String CLEANED = "CLEANED";
    private static final long RETRY_MS = 5000, CLAIM_MS = 10000;
    private static final String COLUMNS =
            "e.execution_id,e.call_id,e.run_id,e.session_id,e.execution_epoch,e.owner_id,e.backend_id,e.container_name,e.container_id,e.status,e.deadline_at";
    private static final String LIVE =
            "EXISTS (SELECT 1 FROM agent_run r WHERE r.run_id=e.run_id AND r.status='RUNNING' AND"
                    + " r.execution_epoch=e.execution_epoch AND r.owner_id=e.owner_id AND"
                    + " r.lease_until>?)";

    public record Execution(
            String id,
            String callId,
            String runId,
            String sessionId,
            long epoch,
            String owner,
            String backendId,
            String containerName,
            String containerId,
            String status,
            long deadlineAt) {}

    private final JdbcTemplate db;
    private final DurableStore store;

    public SandboxExecutions(JdbcTemplate db, DurableStore store) {
        this.db = db;
        this.store = store;
    }

    /** Commits before launching the CLI. The monotonic budget includes database/startup time. */
    public Execution begin(
            DurableStore.Run run, String callId, String backendId, long deadlineNanos) {
        noTransaction();
        if (callId == null
                || !callId.matches("[0-9a-fA-F-]{36}")
                || backendId == null
                || backendId.isBlank()
                || backendId.length() > 128)
            throw new IllegalArgumentException("invalid sandbox execution identity");
        var result = new AtomicReference<Execution>();
        if (!store.fenced(
                run,
                () -> {
                    long at = store.now(),
                            remaining =
                                    TimeUnit.NANOSECONDS.toMillis(
                                            deadlineNanos - System.nanoTime());
                    if (remaining <= 0 || Thread.currentThread().isInterrupted())
                        throw new CancellationException("sandbox start expired");
                    if (remaining > 10000)
                        throw new IllegalArgumentException("invalid sandbox execution budget");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_tool_call WHERE call_id=? AND"
                                            + " run_id=? AND session_id=? AND execution_epoch=? AND"
                                            + " tool_name='sandbox_execute' AND status='STARTED'",
                                    Integer.class,
                                    callId,
                                    run.id(),
                                    run.sessionId(),
                                    run.epoch())
                            != 1) throw new IllegalStateException("sandbox tool is not active");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_tool_permit WHERE call_id=? AND"
                                            + " run_id=? AND execution_epoch=? AND lease_until>?",
                                    Integer.class,
                                    callId,
                                    run.id(),
                                    run.epoch(),
                                    at)
                            != 1)
                        throw new IllegalStateException("sandbox requires a shared tool permit");
                    String id = UUID.randomUUID().toString(),
                            name = "stream-agent-" + id.replace("-", "");
                    db.update(
                            "INSERT INTO"
                                + " agent_sandbox_execution(execution_id,call_id,run_id,session_id,execution_epoch,owner_id,backend_id,container_name,status,deadline_at,created_at,updated_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            id,
                            callId,
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            run.owner(),
                            backendId,
                            name,
                            "STARTING",
                            at + remaining,
                            at,
                            at);
                    result.set(
                            new Execution(
                                    id,
                                    callId,
                                    run.id(),
                                    run.sessionId(),
                                    run.epoch(),
                                    run.owner(),
                                    backendId,
                                    name,
                                    "",
                                    "STARTING",
                                    at + remaining));
                })) throw new CancellationException("sandbox start fenced");
        return result.get();
    }

    /**
     * Physical engine ownership uses the same cleanup leases and backend fencing as tools. No
     * synthetic tool call/permit is created. call_id is a unique internal attempt identity for
     * compatibility with the physical journal; engine_key identifies the Run/epoch. This method is
     * an internal Worker boundary, not an application authorization API.
     */
    public Execution beginEngine(DurableStore.Run run, String backendId, long deadlineNanos) {
        noTransaction();
        if (backendId == null || backendId.isBlank() || backendId.length() > 128)
            throw new IllegalArgumentException("invalid engine backend identity");
        var result = new AtomicReference<Execution>();
        if (!store.fenced(
                run,
                () -> {
                    long at = store.now();
                    long remaining =
                            TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                    if (remaining <= 0 || Thread.currentThread().isInterrupted())
                        throw new CancellationException("engine start expired");
                    if (remaining > TimeUnit.DAYS.toMillis(1))
                        throw new IllegalArgumentException("invalid engine execution budget");
                    String key = run.id() + ":" + run.epoch();
                    var existing =
                            db.query(
                                    "SELECT "
                                            + COLUMNS
                                            + " FROM agent_sandbox_execution e WHERE"
                                            + " e.engine_key=?",
                                    SandboxExecutions::map,
                                    key);
                    // Replaying begin never permits a second launch under the same epoch.
                    if (!existing.isEmpty())
                        throw new IllegalStateException("engine attempt already registered");
                    String id = UUID.randomUUID().toString();
                    String name = "stream-agent-" + id.replace("-", "");
                    db.update(
                            "INSERT INTO agent_sandbox_execution"
                                + "(execution_id,call_id,run_id,session_id,execution_epoch,owner_id,backend_id,container_name,status,deadline_at,created_at,updated_at,engine_key,engine_create_state)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'PREPARED')",
                            id,
                            id,
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            run.owner(),
                            backendId,
                            name,
                            "STARTING",
                            at + remaining,
                            at,
                            at,
                            key);
                    result.set(
                            new Execution(
                                    id,
                                    id,
                                    run.id(),
                                    run.sessionId(),
                                    run.epoch(),
                                    run.owner(),
                                    backendId,
                                    name,
                                    "",
                                    "STARTING",
                                    at + remaining));
                })) throw new CancellationException("engine start fenced");
        return result.get();
    }

    /** The only engine create admission point. Cleanup of PREPARED fences out a late creator. */
    public void requestEngineCreate(DurableStore.Run run, String id) {
        noTransaction();
        if (!store.fenced(
                run,
                () -> {
                    if (db.update(
                                    "UPDATE agent_sandbox_execution SET"
                                        + " engine_create_state='REQUESTED',updated_at=? WHERE"
                                        + " execution_id=? AND run_id=? AND session_id=? AND"
                                        + " execution_epoch=? AND owner_id=? AND engine_key IS NOT"
                                        + " NULL AND engine_create_state='PREPARED' AND"
                                        + " status='STARTING' AND cleanup_token=''",
                                    store.now(),
                                    id,
                                    run.id(),
                                    run.sessionId(),
                                    run.epoch(),
                                    run.owner())
                            != 1) throw new CancellationException("engine create fenced");
                })) throw new CancellationException("engine create owner fenced");
    }

    /**
     * A durable PREPARED row proves the creator never obtained permission to issue Docker create.
     */
    public boolean cleanupPreparedEngine(String id, String token) {
        long at = store.now();
        return db.update(
                        "UPDATE agent_sandbox_execution SET"
                                + " status='CLEANED',updated_at=?,cleanup_token='',"
                                + " cleanup_lease_until=0,cleanup_actor='reconciler',"
                                + " cleanup_reason='engine create not requested; durable admission"
                                + " fenced' WHERE execution_id=? AND engine_key IS NOT NULL AND"
                                + " engine_create_state='PREPARED' AND container_id='' AND"
                                + " status<>'CLEANED' AND cleanup_token=? AND (cleanup_token='' OR"
                                + " cleanup_lease_until>?)",
                        at,
                        id,
                        token,
                        at)
                == 1;
    }

    /**
     * Operator evidence must establish creator quiescence, including outstanding daemon requests.
     * Run state alone cannot establish that fact. Bind the evidence to the exact physical attempt.
     */
    public record EngineCreatorFence(Execution execution, String actor, String evidence) {
        public EngineCreatorFence {
            if (execution == null
                    || actor == null
                    || !actor.matches("[A-Za-z0-9_.@-]{1,128}")
                    || evidence == null
                    || evidence.isBlank()
                    || evidence.length() > 256
                    || evidence.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException(
                        "engine recovery requires bounded creator fence evidence");
        }
    }

    /** Stronger than lease expiry: the original run must exist and its execution be fenced. */
    private boolean engineOwnerFenced(Execution execution) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run WHERE run_id=? AND session_id=? AND"
                            + " (execution_epoch>? OR (execution_epoch=? AND owner_id=? AND status"
                            + " IN ('COMPLETED','FAILED','CANCELLED','RECOVERY_REQUIRED')))",
                        Integer.class,
                        execution.runId(),
                        execution.sessionId(),
                        execution.epoch(),
                        execution.epoch(),
                        execution.owner())
                == 1;
    }

    /** Recheck the exact attempt and the cleanup lease both before I/O and at confirmation. */
    public boolean engineAbsenceEligible(EngineCreatorFence fence, String token) {
        var execution = fence.execution();
        var current = find(execution.id());
        if (current == null
                || !current.containerId().isBlank()
                || !current.runId().equals(execution.runId())
                || !current.sessionId().equals(execution.sessionId())
                || current.epoch() != execution.epoch()
                || !current.owner().equals(execution.owner())
                || !current.backendId().equals(execution.backendId())
                || !current.containerName().equals(execution.containerName())) return false;
        return db.queryForObject(
                                "SELECT COUNT(*) FROM agent_sandbox_execution WHERE execution_id=?"
                                        + " AND engine_key=? AND status='CLEANUP_PENDING' AND"
                                        + " container_id='' AND cleanup_token=? AND"
                                        + " cleanup_lease_until>?",
                                Integer.class,
                                execution.id(),
                                execution.runId() + ":" + execution.epoch(),
                                token,
                                store.now())
                        == 1
                && engineOwnerFenced(execution);
    }

    /** Called only after an authoritative empty execution-label lookup on the recorded daemon. */
    public boolean confirmEngineAbsent(EngineCreatorFence fence, String token) {
        noTransaction();
        if (token == null || !token.matches("[0-9a-f-]{36}")) return false;
        return store.sessionTransaction(
                fence.execution().sessionId(),
                () -> {
                    if (!engineAbsenceEligible(fence, token)) return false;
                    return db.update(
                                    "UPDATE agent_sandbox_execution SET"
                                        + " status='CLEANED',updated_at=?,cleanup_token='',"
                                        + " cleanup_lease_until=0,cleanup_actor=?,cleanup_reason=?"
                                        + " WHERE execution_id=? AND cleanup_token=? AND"
                                        + " cleanup_lease_until>? AND container_id=''",
                                    store.now(),
                                    fence.actor(),
                                    "same daemon; all-container execution-label lookup empty; run"
                                            + " fenced; creator evidence: "
                                            + fence.evidence(),
                                    fence.execution().id(),
                                    token,
                                    store.now())
                            == 1;
                });
    }

    public void running(String id) {
        db.update(
                "UPDATE agent_sandbox_execution SET status='RUNNING',updated_at=? WHERE"
                        + " execution_id=? AND status='STARTING'",
                store.now(),
                id);
    }

    public void observed(String id, String containerId) {
        observed(id, "", containerId);
    }

    public void observed(String id, String token, String containerId) {
        if (containerId == null || !containerId.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("invalid sandbox container identity");
        long at = store.now();
        if (db.update(
                        "UPDATE agent_sandbox_execution SET container_id=?,updated_at=? WHERE"
                                + " execution_id=? AND status<>'CLEANED' AND (container_id='' OR"
                                + " container_id=?) AND cleanup_token=? AND (cleanup_token='' OR"
                                + " cleanup_lease_until>?)",
                        containerId,
                        at,
                        id,
                        containerId,
                        token,
                        at)
                != 1)
            throw new IllegalStateException("sandbox cleanup fenced or container identity changed");
    }

    public void cleanupConfirmed(String id) {
        cleanupConfirmed(id, "");
    }

    public void cleanupConfirmed(String id, String token) {
        long at = store.now();
        db.update(
                "UPDATE agent_sandbox_execution SET"
                    + " status='CLEANED',updated_at=?,cleanup_token='',cleanup_lease_until=0,cleanup_error='',cleanup_actor='reconciler',cleanup_reason='container"
                    + " removal or absence confirmed' WHERE execution_id=? AND status<>'CLEANED'"
                    + " AND cleanup_token=? AND (cleanup_token='' OR cleanup_lease_until>?)",
                at,
                id,
                token,
                at);
    }

    /** First owner-requested stop is due now; subsequent failures keep normal retry backoff. */
    public void requestEngineCleanup(String id) {
        long at = store.now();
        db.update(
                "UPDATE agent_sandbox_execution SET"
                    + " status='CLEANUP_PENDING',updated_at=?,next_cleanup_at=?,cleanup_error='engine_stop'"
                    + " WHERE execution_id=? AND engine_key IS NOT NULL AND status IN"
                    + " ('STARTING','RUNNING') AND cleanup_token=''",
                at,
                at,
                id);
    }

    public void pending(String id, String reason) {
        pending(id, "", reason);
    }

    public void pending(String id, String token, String reason) {
        if (reason == null || !reason.matches("[a-z_]{1,64}"))
            throw new IllegalArgumentException("invalid sandbox cleanup reason");
        long at = store.now();
        db.update(
                "UPDATE agent_sandbox_execution SET"
                    + " status='CLEANUP_PENDING',updated_at=?,next_cleanup_at=?,cleanup_token='',cleanup_lease_until=0,cleanup_error=?"
                    + " WHERE execution_id=? AND status<>'CLEANED' AND cleanup_token=? AND"
                    + " (cleanup_token='' OR cleanup_lease_until>?)",
                at,
                at + RETRY_MS,
                reason,
                id,
                token,
                at);
    }

    public boolean blocksPermitRelease(String callId) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_sandbox_execution WHERE call_id=? AND"
                                + " status<>'CLEANED'",
                        Integer.class,
                        callId)
                > 0;
    }

    public Execution find(String id) {
        var rows =
                db.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM agent_sandbox_execution e WHERE e.execution_id=?",
                        SandboxExecutions::map,
                        id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public List<Execution> reconcileCandidates(String backendId, int limit) {
        return reconcileCandidates(backendId, limit, false);
    }

    public List<Execution> engineReconcileCandidates(String backendId, int limit) {
        return reconcileCandidates(backendId, limit, true);
    }

    private List<Execution> reconcileCandidates(String backendId, int limit, boolean enginesOnly) {
        if (limit < 1 || limit > 64)
            throw new IllegalArgumentException("invalid sandbox cleanup batch");
        long at = store.now();
        return db.query(
                "SELECT "
                        + COLUMNS
                        + " FROM agent_sandbox_execution e WHERE "
                        + (enginesOnly ? "e.engine_key IS NOT NULL AND " : "")
                        + "e.backend_id=? AND"
                        + " e.status<>'CLEANED' AND e.next_cleanup_at<=? AND"
                        + " e.cleanup_lease_until<=? AND (e.status='CLEANUP_PENDING' OR NOT "
                        + LIVE
                        + ") ORDER BY e.next_cleanup_at,e.created_at LIMIT "
                        + limit,
                SandboxExecutions::map,
                backendId,
                at,
                at,
                at);
    }

    /**
     * Rechecks lease/epoch under the Session lock; two reconcilers cannot claim the same attempt.
     */
    public boolean claimCleanup(Execution execution, String backendId, String token) {
        noTransaction();
        if (token == null || !token.matches("[0-9a-f-]{36}"))
            throw new IllegalArgumentException("invalid sandbox cleanup token");
        if (!execution.backendId().equals(backendId)) return false;
        return store.sessionTransaction(
                execution.sessionId(),
                () -> {
                    long at = store.now();
                    var rows =
                            db.query(
                                    "SELECT "
                                            + COLUMNS
                                            + " FROM agent_sandbox_execution e WHERE"
                                            + " e.execution_id=? AND e.backend_id=? AND"
                                            + " e.status<>'CLEANED' AND e.next_cleanup_at<=? AND"
                                            + " e.cleanup_lease_until<=? AND"
                                            + " (e.status='CLEANUP_PENDING' OR NOT "
                                            + LIVE
                                            + ") FOR UPDATE",
                                    SandboxExecutions::map,
                                    execution.id(),
                                    backendId,
                                    at,
                                    at,
                                    at);
                    if (rows.isEmpty()) return false;
                    return db.update(
                                    "UPDATE agent_sandbox_execution SET"
                                        + " status='CLEANUP_PENDING',cleanup_token=?,cleanup_lease_until=?,updated_at=?"
                                        + " WHERE execution_id=?",
                                    token,
                                    at + CLAIM_MS,
                                    at,
                                    execution.id())
                            == 1;
                });
    }

    /** Operator-only recovery hook, never an automatic absence heuristic or public tool. */
    public boolean manualCleanupConfirmed(
            String id, String backendId, String operator, String reason) {
        noTransaction();
        if (operator == null
                || operator.isBlank()
                || operator.length() > 128
                || reason == null
                || reason.isBlank()
                || reason.length() > 512)
            throw new IllegalArgumentException(
                    "sandbox manual confirmation requires an operator and evidence");
        Execution execution = find(id);
        if (execution == null || !execution.backendId().equals(backendId)) return false;
        return store.sessionTransaction(
                execution.sessionId(),
                () -> {
                    long at = store.now();
                    // A human confirmation must not race a live owner or an in-flight automatic
                    // cleanup.
                    var rows =
                            db.query(
                                    "SELECT "
                                            + COLUMNS
                                            + " FROM agent_sandbox_execution e WHERE"
                                            + " e.execution_id=? AND e.status='CLEANUP_PENDING' AND"
                                            + " e.cleanup_lease_until<=? AND NOT "
                                            + LIVE
                                            + " FOR UPDATE",
                                    SandboxExecutions::map,
                                    id,
                                    at,
                                    at);
                    if (rows.isEmpty()) return false;
                    return db.update(
                                    "UPDATE agent_sandbox_execution SET"
                                        + " status='CLEANED',updated_at=?,cleanup_token='',cleanup_lease_until=0,cleanup_error='',cleanup_actor=?,cleanup_reason=?"
                                        + " WHERE execution_id=?",
                                    at,
                                    operator,
                                    reason,
                                    id)
                            == 1;
                });
    }

    private static Execution map(ResultSet row, int ignored) throws SQLException {
        return new Execution(
                row.getString("execution_id"),
                row.getString("call_id"),
                row.getString("run_id"),
                row.getString("session_id"),
                row.getLong("execution_epoch"),
                row.getString("owner_id"),
                row.getString("backend_id"),
                row.getString("container_name"),
                row.getString("container_id"),
                row.getString("status"),
                row.getLong("deadline_at"));
    }

    private static void noTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("sandbox I/O cannot hold an outer transaction");
    }
}
