package org.streamagent.domain.review;

/** Shared SQL identity: changing any original intent field invalidates the quarantine. */
public final class ReviewQuarantine {
    private ReviewQuarantine() {}
    public static final String INTENT_HASH = "SHA2(CAST(JSON_ARRAY(d.delivery_id,d.scope_key,d.repository,d.item_number,d.event_id,d.head_sha,d.action,d.body,d.author_id,d.state,d.review_id,d.url,d.operation_id,d.import_id,d.updated_at) AS CHAR CHARACTER SET utf8mb4),256)";
    public static final String HELD = "EXISTS (SELECT 1 FROM agent_review_delivery_hold h WHERE h.delivery_id=d.delivery_id AND h.scope_key=d.scope_key AND h.intent_hash=" + INTENT_HASH + ")";
}
