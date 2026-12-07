package ro.iapc.rag.retrieval.post.rerank;

import java.util.List;

/** Scores how well each text answers a query (Story 4 Task 1). */
public interface Reranker {

    /**
     * @return one score per text, in the same order. Higher is more relevant. Only compare scores from one call
     * @throws RuntimeException when the model isn't loaded or inference fails; the caller keeps the original order
     */
    double[] score(String query, List<String> texts);
}
