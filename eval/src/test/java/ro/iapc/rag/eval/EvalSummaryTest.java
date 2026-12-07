package ro.iapc.rag.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The context metrics (Story 4 Task 1) are computed from the answer's chunks, apart from retrieval's. */
class EvalSummaryTest {

    private static EvalReport.QuestionResult result(
            String id, boolean answerable, double rr, Boolean contextHit, Double contextRr) {
        return new EvalReport.QuestionResult(
                id,
                answerable,
                List.of(),
                rr > 0,
                rr,
                List.of(),
                contextHit,
                contextRr,
                !answerable,
                0.5,
                true,
                "a",
                null);
    }

    @Test
    void reportsContextMetricsNextToRetrievalMetrics() {
        EvalRunner runner =
                new EvalRunner(null, new EvalProperties(null, null, null, 5, null, "m", false, null, true, null));

        Map<String, Double> metrics = runner.summarize(List.of(
                result("q1", true, 0.5, true, 1.0),
                result("q2", true, 1.0, true, 0.5),
                result("q3", true, 0.0, false, 0.0),
                result("q4", false, 0.0, false, 0.0)));

        assertThat(metrics.get("mrr")).isEqualTo(0.5);
        assertThat(metrics.get("context_mrr")).isEqualTo(0.5);
        assertThat(metrics.get("context_recall_at_k")).isEqualTo(2.0 / 3);
    }

    @Test
    void aRetrievalOnlyRunHasNoContextMetrics() {
        EvalRunner runner =
                new EvalRunner(null, new EvalProperties(null, null, null, 5, null, "m", true, null, null, null));

        Map<String, Double> metrics = runner.summarize(List.of(new EvalReport.QuestionResult(
                "q1", true, List.of("a"), true, 1.0, null, null, null, null, null, null, null, null)));

        assertThat(metrics).containsKeys("recall_at_k", "mrr").doesNotContainKeys("context_mrr", "context_recall_at_k");
    }
}
