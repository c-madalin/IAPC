package ro.iapc.rag.retrieval.post;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ro.iapc.rag.common.api.AnswerRequest;
import ro.iapc.rag.common.api.AnswerResponse;
import ro.iapc.rag.common.api.Chunk;
import ro.iapc.rag.common.api.Stages;
import ro.iapc.rag.platform.StageTimer;
import ro.iapc.rag.retrieval.post.rerank.RerankProperties;
import ro.iapc.rag.retrieval.post.rerank.Reranker;
import ro.iapc.rag.testsupport.FakeChatModel;

/** Story 4 Task 1: the reranker's order reaches the prompt, and any failure keeps retrieval-pre's order. */
class RerankingTest {

    private static final List<Chunk> CANDIDATES = List.of(
            chunk("a", "backups are kept for one year", 0.71),
            chunk("b", "passwords rotate every ninety days", 0.70),
            chunk("c", "incident response within one hour", 0.69));

    private final FakeChatModel chatModel = new FakeChatModel("Every ninety days");
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private AnswerService service;

    @AfterEach
    void close() {
        if (service != null) {
            service.destroy();
        }
    }

    private AnswerService service(Reranker reranker, boolean enabledByDefault, int topK) {
        service = new AnswerService(
                chatModel,
                new AnswerProperties(null, null, topK),
                new StageTimer(meters),
                meters,
                reranker,
                new RerankProperties(enabledByDefault, Path.of("unused"), false, Duration.ofMillis(200), 0, 0));
        return service;
    }

    private static Chunk chunk(String id, String text, double similarity) {
        return new Chunk(id, "doc-" + id, "1", id + ".pdf", 1, 0, text, similarity, similarity);
    }

    private static AnswerRequest request(Boolean rerank) {
        return new AnswerRequest("How often do passwords rotate?", CANDIDATES, new Stages(null, rerank, null));
    }

    /** Scores each text by whether it mentions passwords, then backups, so the order differs from the input. */
    private static final Reranker BY_TOPIC = (query, texts) -> texts.stream()
            .mapToDouble(t -> t.contains("passwords") ? 0.9 : t.contains("backups") ? 0.5 : 0.1)
            .toArray();

    @Test
    void reordersByTheRerankerScoreAndKeepsTheTopK() {
        AnswerResponse response = service(BY_TOPIC, true, 2).answer(request(null));

        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("b", "a");
        assertThat(response.rankedChunks()).extracting(Chunk::score).containsExactly(0.9, 0.5);
        // The threshold in Task 3 reads similarity, which reranking must not touch.
        assertThat(response.rankedChunks()).extracting(Chunk::similarity).containsExactly(0.70, 0.71);
        assertThat(response.topSimilarity()).isEqualTo(0.71);
        assertThat(chatModel.lastPrompt().getContents())
                .containsSubsequence("passwords rotate every ninety days", "backups are kept for one year")
                .doesNotContain("incident response");
        assertThat(meters.find("rag.stage.duration").tag("stage", "rerank").timer())
                .isNotNull();
    }

    @Test
    void stagesRerankFalseSkipsTheReranker() {
        AtomicInteger calls = new AtomicInteger();
        Reranker counting = (query, texts) -> {
            calls.incrementAndGet();
            return BY_TOPIC.score(query, texts);
        };

        AnswerResponse response = service(counting, true, 2).answer(request(false));

        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("a", "b");
        assertThat(calls).hasValue(0);
    }

    @Test
    void stagesRerankTrueOverridesADisabledDefault() {
        AnswerResponse response = service(BY_TOPIC, false, 2).answer(request(true));

        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("b", "a");
    }

    @Test
    void aFailingRerankerKeepsTheOriginalOrder() {
        Reranker broken = (query, texts) -> {
            throw new IllegalStateException("Reranker is still loading");
        };

        AnswerResponse response = service(broken, true, 2).answer(request(null));

        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("a", "b");
        assertThat(response.rankedChunks()).extracting(Chunk::score).containsExactly(0.71, 0.70);
        assertThat(response.refused()).isFalse();
    }

    @Test
    void aSlowRerankerKeepsTheOriginalOrder() {
        Reranker slow = (query, texts) -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return BY_TOPIC.score(query, texts);
        };

        long start = System.nanoTime();
        AnswerResponse response = service(slow, true, 2).answer(request(null));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("a", "b");
    }

    @Test
    void aWrongNumberOfScoresKeepsTheOriginalOrder() {
        AnswerResponse response =
                service((query, texts) -> new double[] {0.9}, true, 2).answer(request(null));

        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("a", "b");
    }

    @Test
    void equalScoresKeepTheVectorOrder() {
        AnswerResponse response =
                service((query, texts) -> new double[] {0.5, 0.5, 0.5}, true, 3).answer(request(null));

        assertThat(response.rankedChunks()).extracting(Chunk::id).containsExactly("a", "b", "c");
    }
}
