package org.streamagent.infrastructure.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.execution.EngineEvent;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** SQL authority for Plan B. No processes, business scheduling, replay or quota admission here. */
public final class EngineHostPoolStore {
    public record Configuration(
            String poolId,
            String hash,
            String daemon,
            String controller,
            int maxHosts,
            int maxSlots,
            long leaseMs,
            long idleMs,
            long maxAgeMs,
            int maxTasks) {
        public Configuration {
            if (poolId == null
                    || !poolId.matches("[a-z0-9-]{1,48}")
                    || !hex(hash)
                    || daemon == null
                    || !daemon.matches("[A-Za-z0-9_.:-]{1,128}")
                    || !uuid(controller)
                    || maxHosts < 1
                    || maxHosts > 4
                    || maxSlots < 1
                    || maxSlots > 2
                    || leaseMs < 1000
                    || leaseMs > 60000
                    || idleMs < 1000
                    || maxAgeMs < 1000
                    || maxTasks < 1)
                throw new IllegalArgumentException("invalid engine pool ledger configuration");
        }
    }

    /** Deployment-resolved non-secret grant/config identity; never includes a bearer token. */
    public record Admission(
            String engine,
            String image,
            String engineConfig,
            String resourceConfig,
            Map<String, String> modelRoute,
            Set<String> tools) {
        public Admission {
            Objects.requireNonNull(engine);
            Objects.requireNonNull(image);
            if (!hex(engineConfig)
                    || !hex(resourceConfig)
                    || modelRoute == null
                    || modelRoute.isEmpty())
                throw new IllegalArgumentException("incomplete engine partition");
            modelRoute = Map.copyOf(modelRoute);
            tools = Set.copyOf(tools);
        }
    }

    public record Host(
            String poolId,
            int index,
            String id,
            long generation,
            String configHash,
            String partition,
            String daemon,
            String container,
            String controller,
            String state,
            long until,
            long born,
            long idle,
            int tasks) {}

    /** Immutable identity, retained after cleanup. Mutable lifecycle is deliberately separate. */
    public record Lease(
            String id,
            Host host,
            int slot,
            long generation,
            String partition,
            String runId,
            String sessionId,
            long epoch,
            String workerOwner,
            long createdAt) {}

    public record LeaseState(
            String state,
            String outcome,
            String settlementHash,
            String receipt,
            int stderrBytes,
            String stderrHash,
            long cleanedAt) {}

    private final JdbcTemplate db;
    private final DurableStore store;
    private final ObjectMapper json;
    private final Configuration config;

    public EngineHostPoolStore(
            JdbcTemplate db, DurableStore store, ObjectMapper json, Configuration config) {
        this.db = db;
        this.store = store;
        this.json = json;
        this.config = config;
        // The PK, followed by a current locked read, arbitrates concurrent initializers.
        try {
            store.transaction(
                    () -> {
                        db.update(
                                "INSERT INTO"
                                    + " agent_engine_pool(pool_id,config_hash,max_hosts,max_slots)"
                                    + " VALUES(?,?,?,?)",
                                config.poolId(),
                                config.hash(),
                                config.maxHosts(),
                                config.maxSlots());
                        return null;
                    });
        } catch (DuplicateKeyException exists) {
            /* checked under lock below */
        }
        store.transaction(
                () -> {
                    var row =
                            db.queryForMap(
                                    "SELECT * FROM agent_engine_pool WHERE pool_id=? FOR UPDATE",
                                    config.poolId());
                    if (!config.hash().equals(row.get("config_hash"))
                            || ((Number) row.get("max_hosts")).intValue() != config.maxHosts()
                            || ((Number) row.get("max_slots")).intValue() != config.maxSlots())
                        throw new IllegalArgumentException(
                                "engine pool configuration conflict; use a new pool ID after"
                                        + " draining");
                    for (int h = 0; h < config.maxHosts(); h++) {
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_engine_pool_host WHERE"
                                                + " pool_id=? AND host_slot=?",
                                        Integer.class,
                                        config.poolId(),
                                        h)
                                != 0) continue;
                        db.update(
                                "INSERT INTO"
                                    + " agent_engine_pool_host(pool_id,host_slot,host_id,config_hash,daemon_id)"
                                    + " VALUES(?,?,?,?,?)",
                                config.poolId(),
                                h,
                                UUID.randomUUID().toString(),
                                config.hash(),
                                config.daemon());
                        for (int s = 0; s < config.maxSlots(); s++)
                            db.update(
                                    "INSERT INTO agent_engine_pool_slot(pool_id,host_slot,slot_id)"
                                            + " VALUES(?,?,?)",
                                    config.poolId(),
                                    h,
                                    s);
                    }
                    for (var host : hosts()) {
                        if (host.index() >= config.maxHosts()
                                || !host.configHash().equals(config.hash()))
                            throw new IllegalArgumentException(
                                    "engine pool host metadata configuration conflict");
                        int slots =
                                db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_engine_pool_slot WHERE"
                                                + " pool_id=? AND host_slot=? AND slot_id<?",
                                        Integer.class,
                                        config.poolId(),
                                        host.index(),
                                        config.maxSlots());
                        int allSlots =
                                db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_engine_pool_slot WHERE"
                                                + " pool_id=? AND host_slot=?",
                                        Integer.class,
                                        config.poolId(),
                                        host.index());
                        if (slots != config.maxSlots() || allSlots != slots)
                            throw new IllegalArgumentException(
                                    "engine pool slot metadata configuration conflict");
                    }
                    return null;
                });
    }

    public Configuration configuration() {
        return config;
    }

    public List<Host> hosts() {
        return db.query(
                "SELECT * FROM agent_engine_pool_host WHERE pool_id=? ORDER BY host_slot",
                EngineHostPoolStore::host,
                config.poolId());
    }

    public Host host(int index) {
        return db.queryForObject(
                "SELECT * FROM agent_engine_pool_host WHERE pool_id=? AND host_slot=?",
                EngineHostPoolStore::host,
                config.poolId(),
                index);
    }

    private static Host host(ResultSet r, int n) throws SQLException {
        return new Host(
                r.getString("pool_id"),
                r.getInt("host_slot"),
                r.getString("host_id"),
                r.getLong("host_generation"),
                r.getString("config_hash"),
                r.getString("partition_hash"),
                r.getString("daemon_id"),
                r.getString("container_id"),
                r.getString("controller_id"),
                r.getString("state"),
                r.getLong("lease_until"),
                r.getLong("born_at"),
                r.getLong("idle_at"),
                r.getInt("task_count"));
    }

    public LeaseState state(Lease l) {
        return db.queryForObject(
                "SELECT * FROM agent_engine_pool_lease_state WHERE lease_id=?",
                (r, n) ->
                        new LeaseState(
                                r.getString("state"),
                                r.getString("outcome"),
                                r.getString("settlement_hash"),
                                r.getString("physical_receipt"),
                                r.getInt("stderr_bytes"),
                                r.getString("stderr_sha256"),
                                r.getLong("cleaned_at")),
                l.id());
    }

    /** No waiting work queue, no admission retry, and no alteration of existing quota ceilings. */
    public Lease acquire(DurableStore.Run run, Admission input) {
        Lease acquired =
                withRun(
                        run,
                        () -> {
                            String partition = partition(run, input);
                            // Lock order: tenant -> API client -> session/run authority -> pool
                            // host ->
                            // slot.
                            // Lock every bounded host row in index order so competing two-slot
                            // claims
                            // serialize.
                            var hosts =
                                    db.query(
                                            "SELECT * FROM agent_engine_pool_host WHERE pool_id=?"
                                                    + " ORDER BY host_slot FOR UPDATE",
                                            EngineHostPoolStore::host,
                                            config.poolId());
                            long now = store.now();
                            if (db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_engine_pool_lease WHERE"
                                                    + " run_id=? AND execution_epoch=?",
                                            Integer.class,
                                            run.id(),
                                            run.epoch())
                                    > 0)
                                throw new CancellationException(
                                        "engine lease already exists; no blind replay");
                            for (var h : hosts) {
                                if (!h.daemon().equals(config.daemon())) continue;
                                boolean fresh = h.state().equals("EMPTY");
                                if (!fresh
                                        && (!h.state().equals("READY")
                                                || !h.controller().equals(config.controller())
                                                || h.until() <= now
                                                || !partition.equals(h.partition()))) continue;
                                if (!fresh && expired(h, now)) {
                                    setHostState(h, "DRAINING");
                                    continue;
                                }
                                var slots =
                                        db.queryForList(
                                                "SELECT * FROM agent_engine_pool_slot WHERE"
                                                    + " pool_id=? AND host_slot=? ORDER BY slot_id"
                                                    + " FOR UPDATE",
                                                config.poolId(),
                                                h.index());
                                for (var s : slots) {
                                    if (s.get("active_lease_id") != null) continue;
                                    long next =
                                            increment(
                                                    ((Number) s.get("lease_generation"))
                                                            .longValue());
                                    int slot = ((Number) s.get("slot_id")).intValue();
                                    if (fresh) {
                                        db.update(
                                                "UPDATE agent_engine_pool_host SET"
                                                    + " host_id=?,host_generation=?,partition_hash=?,controller_id=?,state='PROVISIONING',lease_until=?,born_at=?,idle_at=?,task_count=0,container_id=''"
                                                    + " WHERE pool_id=? AND host_slot=? AND"
                                                    + " host_generation=? AND state='EMPTY'",
                                                UUID.randomUUID().toString(),
                                                increment(h.generation()),
                                                partition,
                                                config.controller(),
                                                now + config.leaseMs(),
                                                now,
                                                now,
                                                config.poolId(),
                                                h.index(),
                                                h.generation());
                                        h = host(h.index());
                                    }
                                    String id = UUID.randomUUID().toString();
                                    if (db.update(
                                                    "UPDATE agent_engine_pool_slot SET"
                                                        + " lease_generation=?,active_lease_id=?,active_run_id=?"
                                                        + " WHERE pool_id=? AND host_slot=? AND"
                                                        + " slot_id=? AND lease_generation=? AND"
                                                        + " active_lease_id IS NULL",
                                                    next,
                                                    id,
                                                    run.id(),
                                                    config.poolId(),
                                                    h.index(),
                                                    slot,
                                                    next - 1)
                                            != 1)
                                        throw new IllegalStateException("slot CAS lost under lock");
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_engine_pool_lease(lease_id,pool_id,host_slot,host_id,host_generation,slot_id,lease_generation,daemon_id,partition_hash,config_hash,controller_id,run_id,session_id,execution_epoch,worker_owner,admission_json,created_at)"
                                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                            id,
                                            config.poolId(),
                                            h.index(),
                                            h.id(),
                                            h.generation(),
                                            slot,
                                            next,
                                            h.daemon(),
                                            partition,
                                            config.hash(),
                                            config.controller(),
                                            run.id(),
                                            run.sessionId(),
                                            run.epoch(),
                                            run.owner(),
                                            encode(input),
                                            now);
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_engine_pool_lease_state(lease_id,state)"
                                                + " VALUES(?,'PREPARED')",
                                            id);
                                    db.update(
                                            "UPDATE agent_engine_pool_host SET"
                                                    + " task_count=task_count+1 WHERE pool_id=? AND"
                                                    + " host_slot=?",
                                            config.poolId(),
                                            h.index());
                                    return new Lease(
                                            id,
                                            host(h.index()),
                                            slot,
                                            next,
                                            partition,
                                            run.id(),
                                            run.sessionId(),
                                            run.epoch(),
                                            run.owner(),
                                            now);
                                }
                            }
                            // A foreign idle cache entry may drain, but this request never waits or
                            // starts business work after reclamation. The caller receives
                            // backpressure.
                            for (var h : hosts)
                                if (h.state().equals("READY")
                                        && h.controller().equals(config.controller())
                                        && h.daemon().equals(config.daemon())
                                        && h.until() > now
                                        && !h.partition().equals(partition)
                                        && activeCount(h) == 0) setHostState(h, "DRAINING");
                            return null;
                        });
        if (acquired == null) throw new EngineEvent.Failure(EngineEvent.Code.BACKPRESSURE);
        return acquired;
    }

    private boolean expired(Host h, long now) {
        return h.tasks() >= config.maxTasks()
                || now - h.born() >= config.maxAgeMs()
                || (activeCount(h) == 0 && now - h.idle() >= config.idleMs());
    }

    private static long increment(long value) {
        if (value == Long.MAX_VALUE) throw new IllegalStateException("engine generation exhausted");
        return value + 1;
    }

    public boolean containerCreated(Lease l, DurableStore.Run run, String container) {
        if (container == null || !container.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("exact container ID required");
        return mutate(
                l,
                run,
                h ->
                        h.state().equals("PROVISIONING")
                                && h.container().isEmpty()
                                && db.update(
                                                "UPDATE agent_engine_pool_host SET container_id=?"
                                                        + " WHERE pool_id=? AND host_slot=? AND"
                                                        + " host_generation=? AND container_id=''",
                                                container,
                                                config.poolId(),
                                                h.index(),
                                                h.generation())
                                        == 1);
    }

    public boolean ready(Lease l, DurableStore.Run run, String container) {
        if (container == null || !container.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("exact container ID required");
        return mutate(
                l,
                run,
                h -> {
                    if (!h.state().equals("PROVISIONING")
                            || (!h.container().isEmpty() && !h.container().equals(container)))
                        return false;
                    return db.update(
                                    "UPDATE agent_engine_pool_host SET state='READY',container_id=?"
                                        + " WHERE pool_id=? AND host_slot=? AND host_generation=?"
                                        + " AND state='PROVISIONING'",
                                    container,
                                    config.poolId(),
                                    h.index(),
                                    h.generation())
                            == 1;
                });
    }

    public boolean running(Lease l, DurableStore.Run run) {
        return mutate(
                l,
                run,
                h ->
                        h.state().equals("READY")
                                && db.update(
                                                "UPDATE agent_engine_pool_lease_state SET"
                                                        + " state='RUNNING' WHERE lease_id=? AND"
                                                        + " state='PREPARED'",
                                                l.id())
                                        == 1);
    }

    public boolean settle(Lease l, DurableStore.Run run, String outcome, String evidenceHash) {
        if (!Set.of("ACCEPTED", "ABORTED", "REJECTED").contains(outcome) || !hex(evidenceHash))
            throw new IllegalArgumentException("invalid settlement");
        return mutate(
                l,
                run,
                h -> {
                    var prior = state(l);
                    if (prior.state().equals("UNKNOWN")) return false;
                    if (!prior.outcome().equals("UNSETTLED"))
                        return prior.outcome().equals(outcome)
                                && prior.settlementHash().equals(evidenceHash);
                    return db.update(
                                    "UPDATE agent_engine_pool_lease_state SET"
                                            + " outcome=?,settlement_hash=? WHERE lease_id=? AND"
                                            + " state='RUNNING' AND outcome='UNSETTLED'",
                                    outcome,
                                    evidenceHash,
                                    l.id())
                            == 1;
                });
    }

    /**
     * Receipt has already been independently checked by the physical runtime, never by task data.
     */
    public boolean release(
            Lease l, DurableStore.Run run, String receipt, int stderrBytes, String stderrHash) {
        if (receipt == null
                || receipt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 32768
                || stderrBytes < 0
                || stderrBytes > 65536
                || !hex(stderrHash))
            throw new IllegalArgumentException("invalid physical evidence");
        return mutate(
                l,
                run,
                h -> {
                    if (!Set.of("READY", "DRAINING", "QUARANTINED").contains(h.state())
                            || state(l).state().equals("UNKNOWN")) return false;
                    if (db.update(
                                    "UPDATE agent_engine_pool_lease_state SET"
                                        + " state='CLEANED',physical_receipt=?,stderr_bytes=?,stderr_sha256=?,cleaned_at=?"
                                        + " WHERE lease_id=? AND state IN ('PREPARED','RUNNING')",
                                    receipt,
                                    stderrBytes,
                                    stderrHash,
                                    store.now(),
                                    l.id())
                            != 1) return false;
                    db.update(
                            "UPDATE agent_engine_pool_slot SET"
                                    + " active_lease_id=NULL,active_run_id=NULL WHERE pool_id=? AND"
                                    + " host_slot=? AND slot_id=? AND active_lease_id=? AND"
                                    + " lease_generation=?",
                            config.poolId(),
                            h.index(),
                            l.slot(),
                            l.id(),
                            l.generation());
                    if (activeCount(h) == 0)
                        db.update(
                                "UPDATE agent_engine_pool_host SET idle_at=? WHERE pool_id=? AND"
                                        + " host_slot=?",
                                store.now(),
                                config.poolId(),
                                h.index());
                    return true;
                });
    }

    public int activeCount(Host h) {
        return db.queryForObject(
                "SELECT COUNT(*) FROM agent_engine_pool_slot WHERE pool_id=? AND host_slot=? AND"
                        + " active_lease_id IS NOT NULL",
                Integer.class,
                config.poolId(),
                h.index());
    }

    public boolean owned(Lease l, DurableStore.Run run) {
        try {
            return mutate(l, run, h -> !Set.of("EMPTY", "UNKNOWN", "REMOVING").contains(h.state()));
        } catch (CancellationException fenced) {
            return false;
        }
    }

    private boolean mutate(Lease l, DurableStore.Run run, Function<Host, Boolean> work) {
        requireIdentity(l, run);
        return withRun(
                run,
                () -> {
                    String admitted =
                            db.queryForObject(
                                    "SELECT admission_json FROM agent_engine_pool_lease WHERE"
                                            + " lease_id=?",
                                    String.class,
                                    l.id());
                    if (!partition(run, decode(admitted)).equals(l.partition())) return false;
                    Host h = locked(l.host());
                    if (!current(l, h) || h.until() <= store.now()) return false;
                    var slots =
                            db.queryForList(
                                    "SELECT active_lease_id,lease_generation FROM"
                                        + " agent_engine_pool_slot WHERE pool_id=? AND host_slot=?"
                                        + " AND slot_id=? FOR UPDATE",
                                    config.poolId(),
                                    h.index(),
                                    l.slot());
                    if (slots.isEmpty()
                            || !l.id().equals(slots.getFirst().get("active_lease_id"))
                            || ((Number) slots.getFirst().get("lease_generation")).longValue()
                                    != l.generation()) return false;
                    return work.apply(h);
                });
    }

    private void requireIdentity(Lease l, DurableStore.Run run) {
        if (!l.runId().equals(run.id())
                || !l.sessionId().equals(run.sessionId())
                || l.epoch() != run.epoch()
                || !l.workerOwner().equals(run.owner())
                || !l.host().poolId().equals(config.poolId()))
            throw new CancellationException("engine lease identity fenced");
    }

    private boolean current(Lease l, Host h) {
        if (!sameHost(l.host(), h)
                || !h.controller().equals(config.controller())
                || !l.partition().equals(h.partition())) return false;
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_engine_pool_lease WHERE lease_id=? AND"
                            + " pool_id=? AND host_slot=? AND host_generation=? AND slot_id=? AND"
                            + " lease_generation=? AND run_id=? AND execution_epoch=? AND"
                            + " controller_id=? AND session_id=? AND worker_owner=? AND"
                            + " partition_hash=? AND config_hash=? AND daemon_id=? AND host_id=?",
                        Integer.class,
                        l.id(),
                        config.poolId(),
                        h.index(),
                        h.generation(),
                        l.slot(),
                        l.generation(),
                        l.runId(),
                        l.epoch(),
                        config.controller(),
                        l.sessionId(),
                        l.workerOwner(),
                        l.partition(),
                        h.configHash(),
                        h.daemon(),
                        h.id())
                == 1;
    }

    private Host locked(Host h) {
        return db.queryForObject(
                "SELECT * FROM agent_engine_pool_host WHERE pool_id=? AND host_slot=? FOR UPDATE",
                EngineHostPoolStore::host,
                config.poolId(),
                h.index());
    }

    private boolean sameHost(Host a, Host b) {
        return a.poolId().equals(b.poolId())
                && a.index() == b.index()
                && a.id().equals(b.id())
                && a.generation() == b.generation()
                && a.daemon().equals(b.daemon())
                && a.configHash().equals(b.configHash())
                && a.partition().equals(b.partition());
    }

    /** Controller CAS cannot renew a predecessor or revive an expired host. */
    public boolean heartbeat(Host expected) {
        return store.transaction(
                () -> {
                    var h = locked(expected);
                    long now = store.now();
                    if (!sameHost(expected, h)
                            || !h.controller().equals(config.controller())
                            || h.until() <= now
                            || !Set.of("PROVISIONING", "READY", "DRAINING", "QUARANTINED")
                                    .contains(h.state())) return false;
                    db.update(
                            "UPDATE agent_engine_pool_host SET lease_until=? WHERE pool_id=? AND"
                                    + " host_slot=?",
                            now + config.leaseMs(),
                            config.poolId(),
                            h.index());
                    return true;
                });
    }

    public boolean drain(Host expected) {
        return changeHost(expected, "DRAINING", false);
    }

    public boolean quarantine(Host expected) {
        return changeHost(expected, "QUARANTINED", false);
    }

    private boolean changeHost(Host expected, String state, boolean expiredOnly) {
        return store.transaction(
                () -> {
                    var h = locked(expected);
                    if (!sameHost(expected, h)
                            || Set.of("EMPTY", "UNKNOWN", "REMOVING").contains(h.state())
                            || (!expiredOnly && !h.controller().equals(config.controller()))
                            || (expiredOnly && h.until() > store.now())) return false;
                    if (state.equals("DRAINING") && h.state().equals("QUARANTINED")) return false;
                    setHostState(h, state);
                    return true;
                });
    }

    private void setHostState(Host h, String state) {
        db.update(
                "UPDATE agent_engine_pool_host SET state=? WHERE pool_id=? AND host_slot=? AND"
                        + " host_generation=?",
                state,
                config.poolId(),
                h.index(),
                h.generation());
    }

    /**
     * Restart never frees/replays a process slot. UNKNOWN is retained until owned disposal proof.
     */
    public int reconcileExpired() {
        return store.transaction(
                () -> {
                    int count = 0;
                    long now = store.now();
                    for (var h :
                            db.query(
                                    "SELECT * FROM agent_engine_pool_host WHERE pool_id=? ORDER BY"
                                            + " host_slot FOR UPDATE",
                                    EngineHostPoolStore::host,
                                    config.poolId())) {
                        if (h.state().equals("EMPTY")
                                || h.state().equals("UNKNOWN")
                                || h.until() > now) continue;
                        setHostState(h, "UNKNOWN");
                        db.update(
                                "UPDATE agent_engine_pool_lease_state SET state='UNKNOWN' WHERE"
                                    + " lease_id IN (SELECT active_lease_id FROM"
                                    + " agent_engine_pool_slot WHERE pool_id=? AND host_slot=? AND"
                                    + " active_lease_id IS NOT NULL)",
                                config.poolId(),
                                h.index());
                        count++;
                    }
                    return count;
                });
    }

    /** Normal recycling requires zero active leases. Quarantine does not kill healthy peers. */
    public boolean beginRemoval(Host expected) {
        return store.transaction(
                () -> {
                    var h = locked(expected);
                    if (!sameHost(expected, h)
                            || !h.controller().equals(config.controller())
                            || !Set.of("DRAINING", "QUARANTINED").contains(h.state())
                            || activeCount(h) != 0) return false;
                    setHostState(h, "REMOVING");
                    return true;
                });
    }

    /** Only an independently verified exact-host absence receipt can close UNKNOWN records. */
    public boolean disposed(Host expected, String exactContainer, String absenceHash) {
        if (!hex(absenceHash) || exactContainer == null || !exactContainer.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("exact absence proof required");
        return store.transaction(
                () -> {
                    var h = locked(expected);
                    if (!sameHost(expected, h)
                            || !h.daemon().equals(config.daemon())
                            || !h.container().equals(exactContainer)
                            || !Set.of("REMOVING", "UNKNOWN").contains(h.state())) return false;
                    db.update(
                            "UPDATE agent_engine_pool_lease_state SET"
                                + " state='CLEANED',physical_receipt=?,cleaned_at=? WHERE lease_id"
                                + " IN (SELECT active_lease_id FROM agent_engine_pool_slot WHERE"
                                + " pool_id=? AND host_slot=? AND active_lease_id IS NOT NULL)",
                            "{\"exactHostAbsenceSha256\":\"" + absenceHash + "\"}",
                            store.now(),
                            config.poolId(),
                            h.index());
                    db.update(
                            "UPDATE agent_engine_pool_slot SET"
                                    + " active_lease_id=NULL,active_run_id=NULL WHERE pool_id=? AND"
                                    + " host_slot=?",
                            config.poolId(),
                            h.index());
                    db.update(
                            "UPDATE agent_engine_pool_host SET"
                                + " state='EMPTY',partition_hash='',container_id='',controller_id='',lease_until=0,born_at=0,idle_at=0,task_count=0"
                                + " WHERE pool_id=? AND host_slot=? AND host_generation=?",
                            config.poolId(),
                            h.index(),
                            h.generation());
                    return true;
                });
    }

    /** Bounded idle/age/task retirement marks drain only. */
    public void retireExpired() {
        store.transaction(
                () -> {
                    long now = store.now();
                    for (var h :
                            db.query(
                                    "SELECT * FROM agent_engine_pool_host WHERE pool_id=? ORDER BY"
                                            + " host_slot FOR UPDATE",
                                    EngineHostPoolStore::host,
                                    config.poolId()))
                        if (h.state().equals("READY")
                                && h.controller().equals(config.controller())
                                && expired(h, now)) setHostState(h, "DRAINING");
                    return null;
                });
    }

    private <T> T withRun(DurableStore.Run run, java.util.function.Supplier<T> work) {
        return store.transaction(
                () -> {
                    var authority =
                            db.queryForMap(
                                    "SELECT s.tenant_id,t.client_id FROM agent_session s LEFT JOIN"
                                            + " agent_api_task t ON t.session_id=s.session_id WHERE"
                                            + " s.session_id=?",
                                    run.sessionId());
                    db.queryForList(
                            "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=? FOR"
                                    + " UPDATE",
                            authority.get("tenant_id"));
                    if (authority.get("client_id") != null)
                        db.queryForList(
                                "SELECT client_id FROM agent_api_client WHERE client_id=? FOR"
                                        + " UPDATE",
                                authority.get("client_id"));
                    var result = new AtomicReference<T>();
                    if (!store.fenced(
                            run,
                            () -> {
                                // MySQL REPEATABLE READ may already have an older snapshot from the
                                // tenant lookup.
                                // This current locked read, not that snapshot, decides the
                                // run/epoch authority.
                                var current =
                                        db.queryForMap(
                                                "SELECT"
                                                    + " session_id,status,execution_epoch,owner_id,lease_until"
                                                    + " FROM agent_run WHERE run_id=? FOR UPDATE",
                                                run.id());
                                if (!run.sessionId().equals(current.get("session_id"))
                                        || !"RUNNING".equals(current.get("status"))
                                        || ((Number) current.get("execution_epoch")).longValue()
                                                != run.epoch()
                                        || !run.owner().equals(current.get("owner_id"))
                                        || ((Number) current.get("lease_until")).longValue()
                                                <= store.now())
                                    throw new CancellationException(
                                            "engine current run authority fenced");
                                result.set(work.get());
                            })) throw new CancellationException("engine run fenced");
                    return result.get();
                });
    }

    private String partition(DurableStore.Run run, Admission in) {
        var rows =
                db.queryForList(
                        "SELECT"
                            + " s.tenant_id,s.user_id,s.agent_id,t.client_id,t.capability_id,t.capability_version,t.definition_json,t.business_reference_json,c.revision,c.grants_json,c.scopes_json,c.enabled,k.scopes_json"
                            + " AS key_scopes,k.revoked,k.expires_at,r.caller_permissions_json,r.caller_identity_json,sc.client_id"
                            + " AS scope_client,sc.business_tenant,sc.business_subject,sc.tenant_hash,sc.subject_hash"
                            + " FROM agent_session s JOIN agent_run r ON r.session_id=s.session_id"
                            + " LEFT JOIN agent_api_task t ON t.session_id=s.session_id LEFT JOIN"
                            + " agent_api_client c ON c.client_id=t.client_id LEFT JOIN"
                            + " agent_api_key k ON k.key_id=t.key_id LEFT JOIN"
                            + " agent_api_session_scope sc ON sc.session_id=s.session_id WHERE"
                            + " r.run_id=? AND s.session_id=? FOR UPDATE",
                        run.id(),
                        run.sessionId());
        if (rows.size() != 1) throw new CancellationException("engine partition missing");
        var r = rows.getFirst();
        boolean api = r.get("client_id") != null;
        if (api
                && (!Boolean.TRUE.equals(r.get("enabled"))
                        || !Boolean.FALSE.equals(r.get("revoked"))
                        || ((Number) r.get("expires_at")).longValue() <= store.now()))
            throw new CancellationException("engine API authority revoked");
        ObjectNode p = json.createObjectNode();
        p.put("tenantId", Objects.toString(r.get("tenant_id"), ""));
        p.put("clientId", api ? (String) r.get("client_id") : "session:" + run.sessionId());
        var business = p.putObject("businessIdentity");
        business.put("user", Objects.toString(r.get("user_id"), ""));
        // Caller business_reference is only an extra conservative discriminator, never authority.
        // Missing authenticated scope gets a private session partition rather than anonymous
        // sharing.
        if (r.get("scope_client") == null) business.put("unscopedSession", run.sessionId());
        else {
            if (!Objects.equals(r.get("client_id"), r.get("scope_client")))
                throw new CancellationException("engine business scope client mismatch");
            for (String key :
                    List.of("business_tenant", "business_subject", "tenant_hash", "subject_hash"))
                business.put(key, Objects.toString(r.get(key), ""));
        }
        business.put(
                "reference",
                Objects.toString(r.get("business_reference_json"), "session:" + run.sessionId()));
        business.set(
                "binding",
                json.valueToTree(
                        db.queryForList(
                                "SELECT provider_id,subject_id,scope_key,authority_epoch FROM"
                                        + " agent_run_admission WHERE run_id=?",
                                run.id())));
        business.put("caller", Objects.toString(r.get("caller_identity_json"), ""));
        p.put("capability", Objects.toString(r.get("capability_id"), r.get("agent_id").toString()));
        p.put(
                "definition",
                TextTerms.hash(
                        Objects.toString(r.get("definition_json"), "session:" + run.sessionId())));
        p.put(
                "version",
                Objects.toString(r.get("capability_version"), "session:" + run.sessionId()));
        var grants = p.putObject("grants");
        grants.put("revision", Objects.toString(r.get("revision"), ""));
        grants.put("values", Objects.toString(r.get("grants_json"), ""));
        grants.set(
                "definitionRevision",
                json.valueToTree(
                        api
                                ? db.queryForList(
                                        "SELECT revision FROM agent_execution_grant_revision WHERE"
                                                + " client_id=?",
                                        r.get("client_id"))
                                : List.of()));
        grants.set(
                "definitions",
                json.valueToTree(
                        api
                                ? db.queryForList(
                                        "SELECT definition_id,definition_version FROM"
                                            + " agent_execution_grant WHERE client_id=? ORDER BY"
                                            + " definition_id,definition_version",
                                        r.get("client_id"))
                                : List.of()));
        var scopes = p.putObject("scopes");
        scopes.put("client", Objects.toString(r.get("scopes_json"), ""));
        scopes.put("key", Objects.toString(r.get("key_scopes"), ""));
        scopes.put("run", Objects.toString(r.get("caller_permissions_json"), ""));
        p.set("tools", json.valueToTree(new TreeSet<>(in.tools())));
        p.set("modelRoute", json.valueToTree(in.modelRoute()));
        p.put("engine", in.engine());
        p.put("image", in.image());
        p.put("resourceConfig", in.resourceConfig());
        p.put("engineConfig", in.engineConfig());
        String canonical = canonical(p);
        if (canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 32768)
            throw new IllegalArgumentException("engine partition exceeds bound");
        return TextTerms.hash(canonical);
    }

    private String encode(Admission input) {
        try {
            String value = json.writeValueAsString(input);
            if (value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096)
                throw new IllegalArgumentException("admission exceeds bound");
            return value;
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("invalid admission", e);
        }
    }

    private Admission decode(String value) {
        try {
            return json.readValue(value, Admission.class);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("invalid immutable admission", e);
        }
    }

    private String canonical(JsonNode node) {
        if (node.isObject()) {
            var names = new TreeSet<String>();
            node.fieldNames().forEachRemaining(names::add);
            var parts = new ArrayList<String>();
            for (String name : names)
                parts.add(json.valueToTree(name).toString() + ":" + canonical(node.get(name)));
            return "{" + String.join(",", parts) + "}";
        }
        if (node.isArray()) {
            var parts = new ArrayList<String>();
            node.forEach(n -> parts.add(canonical(n)));
            return "[" + String.join(",", parts) + "]";
        }
        return node.toString();
    }

    private static boolean hex(String s) {
        return s != null && s.matches("[a-f0-9]{64}");
    }

    private static boolean uuid(String s) {
        return s != null && s.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }
}
