package org.streamagent.domain.access;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.*;

/** Deployment-file opt-in, with proof providers checked before any cleanup can run. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class DeclarativeContextRetentionPolicyProvider
        implements ContextRetentionPolicy.Provider {
    private static final Set<String> FIELDS =
            Set.of(
                    "client",
                    "created_after",
                    "orphan_ms",
                    "success_ms",
                    "failure_ms",
                    "cancel_ms",
                    "usage_providers");
    private final List<ContextRetentionPolicy> policies;

    @Autowired
    public DeclarativeContextRetentionPolicyProvider(
            Environment environment, List<ContextResourceUsage> providers) {
        this(environment.getProperty("agent.api.context.retention-policies-file", ""), providers);
    }

    public DeclarativeContextRetentionPolicyProvider(
            String file, List<ContextResourceUsage> providers) {
        var available = new HashSet<String>();
        for (var provider : providers) available.add(provider.id());
        var clients = new HashSet<String>();
        var result = new ArrayList<ContextRetentionPolicy>();
        for (var value : DeclarativeConfiguration.records(file, "policies")) {
            DeclarativeConfiguration.fields(value, FIELDS, FIELDS);
            var policy =
                    new ContextRetentionPolicy(
                            DeclarativeConfiguration.text(value, "client"),
                            DeclarativeConfiguration.integer(value, "created_after"),
                            DeclarativeConfiguration.integer(value, "orphan_ms"),
                            DeclarativeConfiguration.integer(value, "success_ms"),
                            DeclarativeConfiguration.integer(value, "failure_ms"),
                            DeclarativeConfiguration.integer(value, "cancel_ms"),
                            DeclarativeConfiguration.strings(
                                    value, "usage_providers", "[a-z][a-z0-9.-]{0,63}", 16));
            if (!clients.add(policy.client()) || !available.containsAll(policy.usageProviders()))
                throw DeclarativeConfiguration.invalid();
            result.add(policy);
        }
        policies = List.copyOf(result);
    }

    @Override
    public List<ContextRetentionPolicy> policies() {
        return policies;
    }
}
