package org.streamagent.domain.execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.access.ApiProblem;

import java.util.*;

/** Immutable business authority attached atomically to the existing Run, never another queue. */
@Component
public final class ExecutionAdmissions {
    public record Binding(
            String runId,
            String providerId,
            String subjectId,
            String scopeKey,
            long authorityEpoch) {
        public Binding {
            if (runId == null
                    || !runId.matches("[a-fA-F0-9-]{36}")
                    || providerId == null
                    || !providerId.matches("[a-z][a-z0-9.-]{0,63}")
                    || subjectId == null
                    || !subjectId.matches("[A-Za-z0-9_.:-]{1,128}")
                    || scopeKey == null
                    || !scopeKey.matches("[a-f0-9]{64}")
                    || authorityEpoch < 0)
                throw new IllegalArgumentException("invalid business execution binding");
        }
    }

    private final JdbcTemplate db;
    private final Map<String, BusinessExecutionAdmission> providers;

    public ExecutionAdmissions(JdbcTemplate db, List<BusinessExecutionAdmission> providers) {
        this.db = db;
        var registered = new HashMap<String, BusinessExecutionAdmission>();
        for (var provider : providers) {
            if (provider.id() == null
                    || !provider.id().matches("[a-z][a-z0-9.-]{0,63}")
                    || registered.putIfAbsent(provider.id(), provider) != null)
                throw new IllegalArgumentException(
                        "duplicate or invalid execution admission provider");
        }
        this.providers = Map.copyOf(registered);
    }

    private Binding binding(String run) {
        return binding(run, false);
    }

    private Binding binding(String run, boolean locked) {
        var rows =
                db.query(
                        "SELECT run_id,provider_id,subject_id,scope_key,authority_epoch"
                                + " FROM agent_run_admission WHERE run_id=?"
                                + (locked ? " FOR UPDATE" : ""),
                        (r, n) ->
                                new Binding(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getString(4),
                                        r.getLong(5)),
                        run);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private BusinessExecutionAdmission provider(Binding binding) {
        var provider = providers.get(binding.providerId());
        if (provider == null) throw new ApiProblem(503, "EXECUTION_ADMISSION_PROVIDER_UNAVAILABLE");
        return provider;
    }

    /** Only trusted adapter code calls this, in its outer dispatch transaction before commit. */
    public void bind(Binding binding) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "business admission binding requires dispatch transaction");
        provider(binding).requireClaim(binding);
        // Same lock order as claim: tenant/client -> business -> session. The adapter already
        // owns these locks when its nested WorkItems/ApiTasks submission returns.
        var sessions =
                db.queryForList(
                        "SELECT s.session_id FROM agent_session s JOIN agent_run r"
                                + " ON r.session_id=s.session_id WHERE r.run_id=? FOR UPDATE",
                        binding.runId());
        if (sessions.isEmpty()) throw new ApiProblem(409, "EXECUTION_ADMISSION_RUN_MISSING");
        // A current read matters under MySQL REPEATABLE READ: the dispatch transaction may
        // have opened its snapshot before a concurrent identical binding committed.
        var old = binding(binding.runId(), true);
        if (old != null) {
            if (!old.equals(binding))
                throw new ApiProblem(409, "EXECUTION_ADMISSION_BINDING_CONFLICT");
            return;
        }
        if (!"CREATED"
                .equals(
                        db.queryForObject(
                                "SELECT status FROM agent_run WHERE run_id=?",
                                String.class,
                                binding.runId())))
            throw new ApiProblem(409, "EXECUTION_ADMISSION_ALREADY_STARTED");
        db.update(
                "INSERT INTO"
                    + " agent_run_admission(run_id,provider_id,subject_id,scope_key,authority_epoch)"
                    + " VALUES(?,?,?,?,?)",
                binding.runId(),
                binding.providerId(),
                binding.subjectId(),
                binding.scopeKey(),
                binding.authorityEpoch());
    }

    /** A denied business is skipped without consuming a lease/epoch or aborting the worker scan. */
    public boolean allowsClaim(String run) {
        return claimFailure(run) == null;
    }

    /** Structural denial retained at the shared claim boundary; provider locks precede session. */
    public RecoveryDecisions.Failure claimFailure(String run) {
        var binding = binding(run);
        if (binding == null) return null;
        try {
            provider(binding).requireClaim(binding);
            return null;
        } catch (RuntimeException unavailable) {
            return RecoveryDecisions.classify(unavailable);
        }
    }

    public boolean active(String run) {
        var binding = binding(run);
        if (binding == null) return true;
        try {
            provider(binding).requireActive(binding);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Bounded advisory filter BEFORE per-tenant selection; claim still rechecks under locks. */
    public Set<String> eligibleRuns(Collection<String> runs) {
        if (runs.isEmpty()) return Set.of();
        if (runs.size() > 64)
            throw new IllegalArgumentException("admission candidate page too large");
        var eligible = new HashSet<>(runs);
        String placeholders = String.join(",", Collections.nCopies(runs.size(), "?"));
        var bindings =
                db.query(
                        "SELECT run_id,provider_id,subject_id,scope_key,authority_epoch"
                                + " FROM agent_run_admission WHERE run_id IN ("
                                + placeholders
                                + ")",
                        (r, n) ->
                                new Binding(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getString(4),
                                        r.getLong(5)),
                        runs.toArray());
        for (var binding : bindings) {
            try {
                provider(binding).requireActive(binding);
            } catch (RuntimeException unavailable) {
                eligible.remove(binding.runId());
            }
        }
        return Set.copyOf(eligible);
    }

    /** A continuation must return through its adapter, which freezes a new business binding. */
    public void requireNewRun(String session) {
        if (!db.queryForList(
                        "SELECT a.run_id FROM agent_run_admission a JOIN agent_run r"
                                + " ON r.run_id=a.run_id WHERE r.session_id=? LIMIT 1",
                        session)
                .isEmpty()) throw new ApiProblem(409, "BUSINESS_ADAPTER_CONTINUATION_REQUIRED");
    }
}
