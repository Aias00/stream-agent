package org.streamagent.domain.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.*;

/** Operator-controlled provisioning grants. Only SHA-256 digests belong in configuration. */
@ConfigurationProperties("agent.scim")
public record ScimSettings(
        @DefaultValue("false") boolean enabled,
        List<Tenant> tenants,
        @DefaultValue("8") int httpConcurrency,
        @DefaultValue("60") int tenantRequestsPerMinute,
        @DefaultValue("1200") int globalRequestsPerMinute,
        @DefaultValue("60") int mutationRequestsPerMinute) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public ScimSettings {
        tenants = tenants == null ? List.of() : List.copyOf(tenants);
        if (httpConcurrency < 1
                || httpConcurrency > 64
                || tenantRequestsPerMinute < 1
                || tenantRequestsPerMinute > 10000
                || globalRequestsPerMinute < tenantRequestsPerMinute
                || globalRequestsPerMinute > 100000)
            throw new IllegalArgumentException("invalid SCIM admission limits");
        if (mutationRequestsPerMinute < 1 || mutationRequestsPerMinute > 10000)
            throw new IllegalArgumentException("invalid SCIM write budget");
        if (tenants.size() > 1000 || enabled && tenants.isEmpty())
            throw new IllegalArgumentException("invalid SCIM tenant configuration");
        var ids = new HashSet<String>();
        var keys = new HashSet<String>();
        for (var tenant : tenants) {
            if (!ids.add(tenant.id())) throw new IllegalArgumentException("duplicate SCIM tenant");
            for (String digest : tenant.tokenHashes())
                if (!keys.add(digest))
                    throw new IllegalArgumentException("SCIM credentials must be unique");
        }
    }

    public ScimSettings(boolean enabled, List<Tenant> tenants) {
        this(enabled, tenants, 8, 60, 1200);
    }

    public ScimSettings(
            boolean enabled, List<Tenant> tenants, int concurrency, int perTenant, int global) {
        this(enabled, tenants, concurrency, perTenant, global, 60);
    }

    public ScimSettings() {
        this(false, List.of());
    }

    public record Tenant(String id, Set<String> tokenHashes, Set<String> roleIds) {
        public Tenant {
            TenantGovernance.validateId(id);
            if (tokenHashes == null
                    || tokenHashes.isEmpty()
                    || tokenHashes.size() > 2
                    || tokenHashes.stream().anyMatch(v -> v == null || !v.matches("[a-f0-9]{64}")))
                throw new IllegalArgumentException("invalid SCIM credential digests");
            if (roleIds == null
                    || roleIds.isEmpty()
                    || roleIds.size() > 32
                    || roleIds.stream()
                            .anyMatch(v -> v == null || !v.matches("[A-Za-z0-9_-]{1,64}")))
                throw new IllegalArgumentException("invalid SCIM role grants");
            tokenHashes = Set.copyOf(tokenHashes);
            roleIds = Set.copyOf(roleIds);
        }

        @Override
        public String toString() {
            return "ScimTenant[configuration redacted]";
        }
    }

    @Override
    public String toString() {
        return "ScimSettings[enabled=" + enabled + ", configuration redacted]";
    }
}
