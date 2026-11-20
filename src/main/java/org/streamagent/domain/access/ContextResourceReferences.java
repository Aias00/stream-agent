package org.streamagent.domain.access;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Trusted Java adapters only: additional immutable usage receipts, not a public write tool. Binding
 * and upload/admission/cleanup share tenant -> client -> resource lock order.
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "agent.api.enabled",
        havingValue = "true")
public final class ContextResourceReferences {
    private final JdbcTemplate db;
    private final ContextResources resources;
    private final ApiAccess access;
    private final TenantGovernance governance;
    private final ContextRetentionPolicies policies;
    private final DurableStore store;

    public ContextResourceReferences(
            JdbcTemplate db,
            ContextResources resources,
            ApiAccess access,
            TenantGovernance governance,
            ContextRetentionPolicies policies,
            DurableStore store) {
        this.db = db;
        this.resources = resources;
        this.access = access;
        this.governance = governance;
        this.policies = policies;
        this.store = store;
    }

    /**
     * Additional owner proof for existing business-specific cleanup transactions. Never skips
     * unknown/missing providers; core Task/Run/workflow owners receive the same shared checks.
     */
    public static ContextResourceUsage.Proof retirementProof(
            JdbcTemplate db,
            ContextRetentionPolicies policies,
            Map<String, Object> row,
            long at,
            long floor) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("resource usage proof requires retirement transaction");
        return ContextResourceUsageInspection.references(db, row, at, floor, policies);
    }

    public void bind(
            ApiAccess.Principal caller,
            ContextResources.Ref ref,
            ContextResourceUsage.Reference owner) {
        governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:read");
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_api_context_resource WHERE resource_id=?"
                                            + " AND client_id=? FOR UPDATE",
                                    ref.resource_id(),
                                    caller.clientId());
                    if (rows.size() != 1) throw new ApiProblem(404, "CONTEXT_RESOURCE_NOT_FOUND");
                    var row = rows.getFirst();
                    var resource = ContextResourceUsage.Resource.from(row);
                    if (!caller.businessTenant().equals(resource.tenant())
                            || !caller.businessSubject().equals(resource.subject()))
                        throw new ApiProblem(404, "CONTEXT_RESOURCE_NOT_FOUND");
                    if (ref.revision() != resource.revision()
                            || !ref.sha256().equals(resource.sha256()))
                        throw new ApiProblem(409, "CONTEXT_RESOURCE_CHANGED");
                    var old =
                            db.queryForList(
                                    "SELECT * FROM agent_context_reference WHERE resource_id=? AND"
                                            + " provider_id=? AND owner_kind=? AND owner_id=?",
                                    ref.resource_id(),
                                    owner.provider(),
                                    owner.kind().name(),
                                    owner.ownerId());
                    if (!old.isEmpty()) {
                        var r = old.getFirst();
                        if (((Number) r.get("revision")).longValue() != ref.revision()
                                || !ref.sha256().equals(r.get("sha256"))
                                || ((Number) r.get("owner_revision")).longValue()
                                        != owner.ownerRevision()
                                || !owner.ownerFingerprint().equals(r.get("owner_fingerprint"))
                                || !resource.client().equals(r.get("client_id"))
                                || !ApiAccess.hash(resource.tenant()).equals(r.get("tenant_hash"))
                                || !ApiAccess.hash(resource.subject())
                                        .equals(r.get("subject_hash")))
                            throw new ApiProblem(409, "CONTEXT_OWNER_CONFLICT");
                        return null;
                    }
                    var policy = policies.policy(resource.client());
                    if (policy == null || !policy.usageProviders().contains(owner.provider()))
                        throw new ApiProblem(403, "CONTEXT_OWNER_PROVIDER_DENIED");
                    resources.freeze(caller, List.of(ref));
                    var actual =
                            policies.provider(owner.provider()).owner(resource, owner, store.now());
                    if (actual == null
                            || actual.state() == null
                            || actual.state() == ContextResourceUsage.State.UNKNOWN
                            || !actual.matches(
                                    resource,
                                    owner,
                                    Math.max(store.executionFloor(), policy.createdAfter())))
                        throw new ApiProblem(409, "CONTEXT_OWNER_UNPROVEN");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_context_reference WHERE"
                                            + " resource_id=?",
                                    Integer.class,
                                    ref.resource_id())
                            >= 4096) throw new ApiProblem(429, "CONTEXT_OWNER_LIMITED");
                    db.update(
                            "INSERT INTO"
                                + " agent_context_reference(resource_id,provider_id,owner_kind,owner_id,owner_revision,owner_fingerprint,client_id,tenant_hash,subject_hash,revision,sha256,created_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            ref.resource_id(),
                            owner.provider(),
                            owner.kind().name(),
                            owner.ownerId(),
                            owner.ownerRevision(),
                            owner.ownerFingerprint(),
                            resource.client(),
                            ApiAccess.hash(resource.tenant()),
                            ApiAccess.hash(resource.subject()),
                            ref.revision(),
                            ref.sha256(),
                            store.now());
                    return null;
                });
    }
}
