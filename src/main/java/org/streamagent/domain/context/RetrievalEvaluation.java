package org.streamagent.domain.context;

import java.util.*;

/** Document-level macro evaluation. Labels must be supplied independently of retrieval. */
public final class RetrievalEvaluation {
    private RetrievalEvaluation() {}

    public record Scores(double precisionAtK, double recallAtK, double reciprocalRank) {}

    public static Scores score(List<Retriever.Hit> hits, Set<String> relevantDocuments, int k) {
        if (k < 1 || relevantDocuments.isEmpty())
            throw new IllegalArgumentException("positive k and relevance labels required");
        var ranked = hits.stream().map(Retriever.Hit::document_id).distinct().limit(k).toList();
        int correct = 0;
        double reciprocal = 0;
        for (int i = 0; i < ranked.size(); i++)
            if (relevantDocuments.contains(ranked.get(i))) {
                correct++;
                if (reciprocal == 0) reciprocal = 1.0 / (i + 1);
            }
        return new Scores(
                correct / (double) k, correct / (double) relevantDocuments.size(), reciprocal);
    }
}
