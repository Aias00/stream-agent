package org.streamagent.domain.access;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

/** Compatibility symbol; business proofs now live in deployment-owned usage providers. */
final class LocalContextRetentionBindings {
    private LocalContextRetentionBindings() {}

    static ContextResourceRetention.Bindings inspect(
            JdbcTemplate db, Map<String, Object> resource, long at, long floor) {
        var p =
                ContextResourceUsageInspection.inspect(
                        db,
                        resource,
                        at,
                        floor,
                        new ContextRetentionPolicies(java.util.List.of(), java.util.List.of()),
                        null);
        return new ContextResourceRetention.Bindings(p.refs(), p.blocked(), p.latest());
    }
}
