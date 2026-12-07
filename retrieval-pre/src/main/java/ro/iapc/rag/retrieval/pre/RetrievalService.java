package ro.iapc.rag.retrieval.pre;

import java.util.List;
import java.util.Map;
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
 * Retrieval on the active index: filter validation (Story 3 Task 1), query normalization (Task 2), acronym expansion
 * (Task 3), then similarity search. Multi-query fusion (Task 4) is still to come.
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

    private final VectorStoreProvider stores;
    private final ChunkQueries chunkQueries;
    private final RetrievalProperties properties;
    private final StageTimer timer;
    private final AcronymExpander acronyms;

    public RetrievalService(
            VectorStoreProvider stores,
            ChunkQueries chunkQueries,
            RetrievalProperties properties,
            StageTimer timer,
            AcronymExpander acronyms) {
        this.stores = stores;
        this.chunkQueries = chunkQueries;
        this.properties = properties;
        this.timer = timer;
        this.acronyms = acronyms;
    }

    public RetrieveResponse retrieve(RetrieveRequest request) {
        if (request.query() == null || request.query().isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        if (request.query().length() > properties.maxQueryLength()) {
            throw new IllegalArgumentException("query is longer than " + properties.maxQueryLength() + " characters");
        }
        Filter.Expression filter = filterFor(request.rawFilters());
        int topN = Math.min(request.topN() == null ? properties.defaultTopN() : request.topN(), properties.maxTopN());
        AcronymExpander.Expansion expansion = acronyms.expand(QueryNormalizer.normalize(request.query()));
        String normalized = expansion.query();
        // The original query is kept in the log (Story 3 Task 2). Line breaks are escaped so it stays one line.
        log.info(
                "Query prepared: original=\"{}\" searched=\"{}\" acronyms={}",
                oneLine(request.query()),
                normalized,
                expansion.acronyms());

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
     * Builds the search filter. No filter parameters means the latest version only. Otherwise the parsed conditions
     * are ANDed with {@code is_latest == true}, unless one of them is on {@code version}: that searches the named
     * version instead, which is how older content of a dynamic document is reached (Story 2 Task 2). Chunks still
     * being written have no {@code version}, so a version filter never matches them.
     */
    static Filter.Expression filterFor(Map<String, List<String>> rawFilters) {
        MetadataFilter parsed = MetadataFilterParser.parse(rawFilters);
        if (parsed == null) {
            return LATEST_ONLY;
        }
        if (parsed.pinsVersion()) {
            return parsed.expression();
        }
        // build() drops a top-level group, so group again: && binds tighter than || in the JSON path.
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        return b.and(
                        new FilterExpressionBuilder.Op(LATEST_ONLY),
                        b.group(new FilterExpressionBuilder.Op(parsed.expression())))
                .build();
    }

    private static String oneLine(String s) {
        return s.replace("\r", "\\r").replace("\n", "\\n");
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
