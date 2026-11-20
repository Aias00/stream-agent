package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.resources.SnapshotVirtualDiffProvider;
import org.streamagent.domain.resources.VersionedResourceProvider;

/** Serves frozen PR discussion excerpts via the generic virtual diff SPI without coupling core. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.review-business-enabled"},
        havingValue = "true")
public final class ReviewDiscussionVirtualDiffProvider implements SnapshotVirtualDiffProvider {
    static final String VIRTUAL_PATH = "review-discussion";
    private final JdbcTemplate db;
    private final ApiAccess access;

    public ReviewDiscussionVirtualDiffProvider(JdbcTemplate db, ApiAccess access) {
        this.db = db;
        this.access = access;
    }

    @Override
    public String virtualPath() {
        return VIRTUAL_PATH;
    }

    @Override
    public VersionedResourceProvider.DiffPage readPage(
            String baseId, String headId, int offset, int maxChars, Runnable guard) {
        guard.run();
        var rows =
                db.queryForList(
                        "SELECT e.snapshot_json,v.comparison_json FROM agent_review_evidence v JOIN"
                            + " agent_review_event e ON e.event_id=v.event_id WHERE"
                            + " JSON_UNQUOTE(JSON_EXTRACT(v.comparison_json,'$.resource_id'))=? AND"
                            + " JSON_UNQUOTE(JSON_EXTRACT(v.comparison_json,'$.base_resource_id'))=?"
                            + " LIMIT 2",
                        headId,
                        baseId);
        if (rows.size() != 1) throw new ApiProblem(404, "REVIEW_DISCUSSION_NOT_BOUND");
        var frozen = access.decode((String) rows.getFirst().get("snapshot_json"), JsonNode.class);
        var expected =
                access.decode((String) rows.getFirst().get("comparison_json"), JsonNode.class);
        String all = ReviewDiscussion.text(frozen);
        if (!ApiAccess.hash(all).equals(expected.path("discussion_sha256").asText()))
            throw new ApiProblem(409, "REVIEW_DISCUSSION_CHANGED");
        if (offset < 0
                || offset > all.length()
                || offset > 0
                        && offset < all.length()
                        && Character.isLowSurrogate(all.charAt(offset)))
            throw new IllegalArgumentException("invalid diff cursor");
        int next = Math.min(all.length(), offset + maxChars);
        if (next > offset && next < all.length() && Character.isHighSurrogate(all.charAt(next - 1)))
            next--;
        return new VersionedResourceProvider.DiffPage(
                all.substring(offset, next), ApiAccess.hash(all), all.length(), next, null);
    }
}
