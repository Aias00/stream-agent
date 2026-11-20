package org.streamagent.domain.access;

import org.springframework.stereotype.Component;

import java.util.*;

/** Immutable deployment registry. Missing/throwing proof providers affect only their resources. */
@Component
public final class ContextRetentionPolicies {
    private final Map<String, ContextRetentionPolicy> policies;
    private final Map<String, ContextResourceUsage> usages;

    public ContextRetentionPolicies(
            List<ContextRetentionPolicy.Provider> registrations,
            List<ContextResourceUsage> providers) {
        var p = new TreeMap<String, ContextRetentionPolicy>();
        for (var registration : registrations)
            for (var policy : registration.policies())
                if (p.putIfAbsent(policy.client(), policy) != null)
                    throw new IllegalArgumentException("duplicate client retention policy");
        var u = new TreeMap<String, ContextResourceUsage>();
        for (var provider : providers) {
            if (provider.id() == null
                    || !provider.id().matches("[a-z][a-z0-9.-]{0,63}")
                    || u.putIfAbsent(provider.id(), provider) != null)
                throw new IllegalArgumentException("duplicate or invalid resource usage provider");
        }
        policies = Map.copyOf(p);
        usages = Map.copyOf(u);
    }

    public boolean enabled() {
        return policies.values().stream().anyMatch(ContextRetentionPolicy::enabled);
    }

    public ContextRetentionPolicy policy(String client) {
        return policies.get(client);
    }

    public ContextResourceUsage provider(String id) {
        var p = usages.get(id);
        if (p == null) throw new IllegalStateException("resource usage provider unavailable");
        return p;
    }

    public ContextResourceUsage.Proof inspect(
            ContextRetentionPolicy policy,
            ContextResourceUsage.Resource resource,
            long at,
            long floor) {
        var proof = ContextResourceUsage.Proof.EMPTY;
        for (var id : new TreeSet<>(policy.usageProviders()))
            proof = proof.plus(Objects.requireNonNull(provider(id).inspect(resource, at, floor)));
        return proof;
    }
}
