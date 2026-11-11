package org.streamagent.domain.context;

import java.util.List;

public interface Retriever {
    /** Opt in only when repeated reads before model admission have no external effects. */
    default boolean replaySafeBeforeModelAdmission() {
        return false;
    }

    record Hit(
            String chunk_id,
            String document_id,
            String title,
            String source,
            double score,
            String text,
            long document_revision,
            String index_version) {
        public Hit(
                String chunk_id,
                String document_id,
                String title,
                String source,
                double score,
                String text) {
            this(chunk_id, document_id, title, source, score, text, 0, "unknown");
        }

        public Hit {
            if (document_revision < 0)
                throw new IllegalArgumentException("invalid document revision");
            if (index_version == null) index_version = "unknown";
        }
    }

    List<Hit> retrieve(String session, String query, int topK, int characterBudget);

    default List<Hit> retrieveForRun(
            org.streamagent.infrastructure.persistence.DurableStore.Run run,
            String query,
            int topK,
            int characterBudget) {
        return retrieve(run.sessionId(), query, topK, characterBudget);
    }
}
