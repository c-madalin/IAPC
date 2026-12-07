package ro.iapc.rag.retrieval.post.rerank;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runs the real pinned model. Skipped unless {@code RERANK_TEST_MODEL_DIR} names a folder with {@code model.onnx} and
 * {@code tokenizer.json} (CI doesn't download 90 MB). The files' checksums are verified first.
 */
@EnabledIfEnvironmentVariable(named = "RERANK_TEST_MODEL_DIR", matches = ".+")
class CrossEncoderRerankerTest {

    private static CrossEncoderReranker reranker;

    @BeforeAll
    static void load() throws Exception {
        Path dir = Path.of(System.getenv("RERANK_TEST_MODEL_DIR"));
        ModelFiles.ensure(dir, PinnedModel.FILES, false, (url, target) -> {
            throw new AssertionError("no download in tests");
        });
        reranker = CrossEncoderReranker.loadNow(dir, 512, 4);
    }

    @AfterAll
    static void close() {
        reranker.close();
    }

    @Test
    void scoresTheAnsweringPassageHighest() {
        double[] scores = reranker.score(
                "How long must passwords be?",
                List.of(
                        "Backups are encrypted and kept for one year in a separate region.",
                        "Passwords must be at least 12 characters long and are checked against breach lists.",
                        "Report a lost laptop to IT within one hour so it can be wiped remotely."));

        assertThat(scores).hasSize(3);
        assertThat(scores[1]).isGreaterThan(scores[0]).isGreaterThan(0.5);
        assertThat(scores[1]).isGreaterThan(scores[2]);
        assertThat(java.util.Arrays.stream(scores))
                .allSatisfy(s -> assertThat(s).isBetween(0.0, 1.0));
    }

    @Test
    void handlesTwentyLongChunksAndReportsTheLatency() {
        String filler = "The security handbook describes access reviews, encryption, logging and training. ";
        List<String> chunks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            chunks.add(filler.repeat(40) + " Chunk " + i);
        }
        reranker.score("warm up", chunks.subList(0, 2));

        long start = System.nanoTime();
        double[] scores = reranker.score("How often are access rights reviewed?", chunks);
        long ms = (System.nanoTime() - start) / 1_000_000;

        System.out.printf("Reranked 20 chunks of about 500 tokens in %d ms%n", ms);
        assertThat(scores).hasSize(20);
    }

    @Test
    void anEmptyListNeedsNoModelCall() {
        assertThat(reranker.score("q", List.of())).isEmpty();
    }
}
