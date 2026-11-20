package org.streamagent.domain.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/**
 * Review-only immutable event/source/archive/preparation proofs. No provider call leaves the DB.
 * Fresh closed-PR GET/graph revalidation remains exclusively in ClosedPrEvidenceRetention.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ReviewContextRetentionUsage implements ContextResourceUsage {
    private final JdbcTemplate db;

    public ReviewContextRetentionUsage(JdbcTemplate db) {
        this.db = db;
    }

    public String id() {
        return "review.context";
    }

    public Proof inspect(Resource r, long at, long floor) {
        var row = new HashMap<String, Object>();
        row.put("resource_id", r.id());
        row.put("client_id", r.client());
        row.put("business_tenant", r.tenant());
        row.put("business_subject", r.subject());
        row.put("tenant_hash", ApiAccess.hash(r.tenant()));
        row.put("subject_hash", ApiAccess.hash(r.subject()));
        row.put("revision", r.revision());
        row.put("sha256", r.sha256());
        row.put("idempotency_hash", r.idempotencyHash());
        return ReviewContextRetentionBindings.inspect(db, row, at, floor);
    }
}
