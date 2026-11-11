package org.streamagent.domain.context;

import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.List;

/** Authorized, execution-scoped guidance; it never grants tool or resource permissions. */
public interface Skills {
    /**
     * Includes open, message selection, provenance and scope cleanup; custom implementations
     * default to no replay.
     */
    default boolean replaySafeBeforeModelAdmission() {
        return false;
    }

    interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    record Applied(String id, long revision, String sha256) {}

    Scope open(DurableStore.Run run);

    List<Models.Message> messages(String session);

    /**
     * The first exposure may use the effective query after ASR; implementations freeze it for this
     * scope.
     */
    default List<Models.Message> messages(String session, String query) {
        return messages(session);
    }

    List<Applied> provenance(String session);

    void checkActive(String session);
}
