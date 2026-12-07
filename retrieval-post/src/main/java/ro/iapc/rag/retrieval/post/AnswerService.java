package ro.iapc.rag.retrieval.post;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;
import ro.iapc.rag.common.MetricNames;
import ro.iapc.rag.common.api.AnswerRequest;
import ro.iapc.rag.common.api.AnswerResponse;
import ro.iapc.rag.common.api.Chunk;
import ro.iapc.rag.common.api.Citation;
import ro.iapc.rag.common.api.Stages;
import ro.iapc.rag.platform.StageTimer;
import ro.iapc.rag.retrieval.post.rerank.RerankProperties;
import ro.iapc.rag.retrieval.post.rerank.Reranker;

/**
 * Answers from retrieval-pre's candidates: rerank them with the cross-encoder (Story 4 Task 1), put the best
 * {@code max-context-chunks} into a prompt, and make one LLM call. Neighbor stitching (Task 2) and the similarity
 * threshold (Task 3) come next.
 */
@Service
public class AnswerService implements DisposableBean {

    static final String NO_ANSWER = "I don't know.";

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);

    private static final String SYSTEM_PROMPT = """
            You answer questions about internal documents.
            Use only the CONTEXT blocks below. If they don't contain the answer, reply exactly: I don't know.
            Cite the blocks you used by their header, for example [source: policy.pdf, version: 1, page: 3].
            """;

    private final ChatModel chatModel;
    private final AnswerProperties properties;
    private final StageTimer timer;
    private final MeterRegistry meters;
    private final Reranker reranker;
    private final RerankProperties rerankProperties;
    // Runs the reranker so a slow call can be abandoned at the timeout.
    private final ExecutorService rerankExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public AnswerService(
            ChatModel chatModel,
            AnswerProperties properties,
            StageTimer timer,
            MeterRegistry meters,
            Reranker reranker,
            RerankProperties rerankProperties) {
        this.chatModel = chatModel;
        this.properties = properties;
        this.timer = timer;
        this.meters = meters;
        this.reranker = reranker;
        this.rerankProperties = rerankProperties;
    }

    public AnswerResponse answer(AnswerRequest request) {
        if (request.query() == null || request.query().isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        List<Chunk> chunks = request.chunks() == null ? List.of() : request.chunks();
        Double topSimilarity = chunks.stream()
                .map(Chunk::similarity)
                .filter(Objects::nonNull)
                .max(Double::compare)
                .orElse(null);
        if (chunks.isEmpty()) {
            log.info("No chunks for query, refusing");
            meters.counter(MetricNames.REFUSALS).increment();
            return new AnswerResponse(NO_ANSWER, List.of(), true, List.of(), null);
        }

        boolean rerank = Stages.orDefaults(request.stages()).rerankOr(rerankProperties.enabled());
        List<Chunk> ordered = rerank ? timer.time("rerank", () -> rerank(request.query(), chunks)) : chunks;
        List<Chunk> context =
                ordered.stream().limit(properties.maxContextChunks()).toList();
        Prompt prompt = new Prompt(List.of(
                new SystemMessage(SYSTEM_PROMPT),
                new UserMessage(contextBlock(context) + "\nQUESTION: " + request.query())));
        ChatResponse response = timer.time("llm", () -> chatModel.call(prompt));
        String answer = response.getResult().getOutput().getText();
        boolean refused = answer == null || answer.strip().startsWith("I don't know");
        recordUsage(response, refused);
        log.info(
                "Answered from {} of {} chunks, rerank={}, refused={}", context.size(), chunks.size(), rerank, refused);
        List<Citation> citations = refused
                ? List.of()
                : context.stream().map(Citation::of).distinct().toList();
        return new AnswerResponse(answer, citations, refused, context, topSimilarity);
    }

    @Override
    public void destroy() {
        rerankExecutor.shutdownNow();
    }

    /**
     * Orders the candidates by the cross-encoder's score, best first, and writes that score into {@code score}. If the
     * reranker fails or takes longer than the timeout, the candidates keep retrieval-pre's order.
     */
    List<Chunk> rerank(String query, List<Chunk> candidates) {
        List<String> texts = candidates.stream().map(Chunk::text).toList();
        Future<double[]> call = rerankExecutor.submit(() -> reranker.score(query, texts));
        double[] scores;
        try {
            scores = call.get(rerankProperties.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            log.warn("Reranker took longer than {}, keeping the vector order", rerankProperties.timeout());
            return candidates;
        } catch (ExecutionException e) {
            log.warn(
                    "Reranker failed, keeping the vector order: {}",
                    e.getCause().getMessage());
            return candidates;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return candidates;
        }
        if (scores == null || scores.length != candidates.size()) {
            log.warn(
                    "Reranker returned {} scores for {} chunks, keeping the vector order",
                    scores == null ? null : scores.length,
                    candidates.size());
            return candidates;
        }
        return IntStream.range(0, candidates.size())
                .boxed()
                // Stable sort: equal scores keep retrieval-pre's order.
                .sorted(Comparator.comparingDouble((Integer i) -> scores[i]).reversed())
                .map(i -> candidates.get(i).withScore(scores[i]))
                .toList();
    }

    private void recordUsage(ChatResponse response, boolean refused) {
        if (refused) {
            meters.counter(MetricNames.REFUSALS).increment();
        }
        var usage =
                response.getMetadata() == null ? null : response.getMetadata().getUsage();
        if (usage != null) {
            if (usage.getPromptTokens() != null) {
                meters.counter(MetricNames.LLM_TOKENS, "type", "prompt").increment(usage.getPromptTokens());
            }
            if (usage.getCompletionTokens() != null) {
                meters.counter(MetricNames.LLM_TOKENS, "type", "completion").increment(usage.getCompletionTokens());
            }
        }
    }

    static String contextBlock(List<Chunk> chunks) {
        return chunks.stream()
                .map(c -> "CONTEXT [source: %s, version: %s, page: %s]%n%s%n"
                        .formatted(c.source(), c.version(), c.page(), c.text()))
                .collect(Collectors.joining("\n"));
    }
}
