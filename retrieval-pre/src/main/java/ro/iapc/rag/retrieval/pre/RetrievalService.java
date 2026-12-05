package ro.iapc.rag.retrieval.pre;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
import ro.iapc.rag.common.MetadataKeys;
import ro.iapc.rag.common.api.Chunk;
import ro.iapc.rag.common.api.RetrieveRequest;
import ro.iapc.rag.common.api.RetrieveResponse;
import ro.iapc.rag.platform.StageTimer;
import ro.iapc.rag.store.ChunkMapper;
import ro.iapc.rag.store.ChunkQueries;
import ro.iapc.rag.store.VectorIndex;
import ro.iapc.rag.store.VectorStoreProvider;

/**
 * Walking-skeleton retrieval: plain similarity search on the active index. Story 3 adds, in this order: filter
 * validation (Task 1), query normalization (Task 2), acronym expansion (Task 3) and multi-query fusion (Task 4).
 */
@Service
public class RetrievalService {

    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);

    /**
     * Applied to every search without a {@code version} filter, so old versions and chunks that are still being
     * written stay out of results.
     */
    static final Filter.Expression LATEST_ONLY =
            new FilterExpressionBuilder().eq(MetadataKeys.IS_LATEST, true).build();

    /** The only filters accepted until Story 3 Task 1 parses the rest. Story 2 Task 2 needs both. */
    static final Set<String> VERSION_FILTERS = Set.of(MetadataKeys.VERSION, MetadataKeys.DOC_ID);

    private final VectorStoreProvider stores;
    private final ChunkQueries chunkQueries;
    private final RetrievalProperties properties;
    private final StageTimer timer;

    public RetrievalService(
            VectorStoreProvider stores, ChunkQueries chunkQueries, RetrievalProperties properties, StageTimer timer) {
        this.stores = stores;
        this.chunkQueries = chunkQueries;
        this.properties = properties;
        this.timer = timer;
    }

    public RetrieveResponse retrieve(RetrieveRequest request) {
        if (request.query() == null || request.query().isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        Filter.Expression filter = filterFor(request.rawFilters());
        int topN = Math.min(request.topN() == null ? properties.defaultTopN() : request.topN(), properties.maxTopN());
        String normalized = request.query().strip();

        List<Chunk> chunks = timer.time(
                "vector_search",
                () -> stores
                        .active()
                        .similaritySearch(SearchRequest.builder()
                                .query(normalized)
                                .topK(topN)
                                .similarityThresholdAll()
                                .filterExpression(filter)
                                .build())
                        .stream()
                        .map(ChunkMapper::toChunk)
                        .toList());
        log.info("Retrieved {} chunks for query of {} chars (topN={})", chunks.size(), normalized.length(), topN);
        return new RetrieveResponse(chunks, normalized);
    }

    /**
     * Builds the search filter. No filter means the latest version only. {@code version} (one value) searches that
     * version instead, which is how older content of a dynamic document is reached (Story 2 Task 2), and
     * {@code doc_id} (one value) narrows to one document. Chunks still being written have no {@code version}, so a
     * version filter never matches them. Any other field is refused.
     *
     * <p>TODO(story-3-task-1): replace with the validated filter parser and AND the default with the parsed filters.
     */
    static Filter.Expression filterFor(Map<String, List<String>> rawFilters) {
        if (rawFilters == null || rawFilters.isEmpty()) {
            return LATEST_ONLY;
        }
        for (String field : rawFilters.keySet()) {
            if (!VERSION_FILTERS.contains(field)) {
                throw new IllegalArgumentException("Unsupported filter field: " + field + ". Valid fields: "
                        + VERSION_FILTERS.stream().sorted().toList());
            }
        }
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        String version = single(rawFilters, MetadataKeys.VERSION);
        String docId = single(rawFilters, MetadataKeys.DOC_ID);
        FilterExpressionBuilder.Op base =
                version != null ? b.eq(MetadataKeys.VERSION, version) : b.eq(MetadataKeys.IS_LATEST, true);
        return (docId == null ? base : b.and(base, b.eq(MetadataKeys.DOC_ID, docId))).build();
    }

    private static String single(Map<String, List<String>> rawFilters, String field) {
        List<String> values = rawFilters.get(field);
        if (values == null) {
            return null;
        }
        if (values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()) {
            throw new IllegalArgumentException("Filter " + field + " takes exactly one value, got " + values);
        }
        return values.getFirst().strip();
    }

    /** Chunks around {@code index} in the same document version, for neighbor stitching in retrieval-post. */
    public List<Chunk> neighbors(String docId, String version, int index, int window) {
        if (window < 0 || window > 10) {
            throw new IllegalArgumentException("window must be between 0 and 10");
        }
        VectorIndex active = stores.activeIndex();
        return chunkQueries.byIndexRange(active, docId, version, Math.max(0, index - window), index + window);
    }
}
