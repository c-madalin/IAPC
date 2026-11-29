package ro.iapc.rag.ingeststatic;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;
import ro.iapc.rag.common.MetadataKeys;
import ro.iapc.rag.common.MetricNames;
import ro.iapc.rag.ingest.Checksums;
import ro.iapc.rag.ingest.ChunkMetadata;
import ro.iapc.rag.ingest.PdfChunker;
import ro.iapc.rag.store.ChunkQueries;
import ro.iapc.rag.store.ChunkWriter;
import ro.iapc.rag.store.ManifestEntry;
import ro.iapc.rag.store.ManifestRepository;
import ro.iapc.rag.store.VectorIndex;
import ro.iapc.rag.store.VectorStoreProvider;

/**
 * Static PDF ingestion: rag-ingest's chunker, then {@link ChunkWriter} replaces the document's chunks atomically.
 * A file whose checksum matches the manifest is skipped. A changed file is re-ingested as the next version and its
 * old chunks are replaced in one step, so queries never see a mix of old and new content.
 */
@Service
public class PdfIngestionService {

    private static final Logger log = LoggerFactory.getLogger(PdfIngestionService.class);

    private final VectorStoreProvider stores;
    private final ChunkQueries chunkQueries;
    private final ChunkWriter chunkWriter;
    private final ManifestRepository manifest;
    private final IngestProperties properties;
    private final MeterRegistry meters;

    public PdfIngestionService(
            VectorStoreProvider stores,
            ChunkQueries chunkQueries,
            ChunkWriter chunkWriter,
            ManifestRepository manifest,
            IngestProperties properties,
            MeterRegistry meters) {
        this.stores = stores;
        this.chunkQueries = chunkQueries;
        this.chunkWriter = chunkWriter;
        this.manifest = manifest;
        this.properties = properties;
        this.meters = meters;
    }

    /** Ingests every PDF matching {@code rag.ingest.resources}. A failing file is logged and skipped. */
    public List<ManifestEntry> syncAll() {
        Resource[] pdfs;
        try {
            pdfs = new PathMatchingResourcePatternResolver().getResources(properties.resources());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot list " + properties.resources(), e);
        }
        log.info("Syncing {} PDFs from {}", pdfs.length, properties.resources());
        List<ManifestEntry> results = new ArrayList<>();
        for (Resource pdf : pdfs) {
            try {
                results.add(ingest(pdf));
            } catch (RuntimeException e) {
                log.error("Failed to ingest {}", pdf.getFilename(), e);
                meters.counter(MetricNames.INGEST_FAILURES, "source_type", "static")
                        .increment();
            }
        }
        return results;
    }

    public ManifestEntry ingest(Resource pdf) {
        VectorIndex index = stores.activeIndex();
        String filename = pdf.getFilename();
        String docId = docIdFor(filename);
        String checksum = Checksums.sha256(pdf);

        Optional<ManifestEntry> previous = manifest.findLatest(docId, index.tableName());
        if (previous.isPresent() && isUnchanged(previous.get(), checksum, index)) {
            log.info(
                    "Skipped {}: unchanged since version {}",
                    filename,
                    previous.get().version());
            return previous.get();
        }
        String version = previous.map(p -> nextVersion(p.version())).orElse("1");

        List<Document> chunks = new ChunkMetadata(docId, version, filename, checksum, index.embeddingModel())
                .applyTo(new PdfChunker(properties.chunkSize(), properties.chunkOverlap()).chunk(pdf));

        // Nothing is published until the new chunks are embedded, so a failure here leaves the previous version and
        // its manifest row as they were.
        ChunkWriter.Result written = chunkWriter.write(index, docId, chunks, ChunkWriter.Retire.DELETE);

        ManifestEntry entry = new ManifestEntry(
                docId,
                version,
                filename,
                ManifestEntry.SourceType.STATIC,
                checksum,
                index.embeddingModel(),
                index.tableName(),
                chunks.size(),
                null);
        manifest.replace(entry);
        meters.counter(MetricNames.INGESTED_CHUNKS, "source_type", "static").increment(chunks.size());
        log.info(
                "Ingested {} as {} version {} ({} chunks into {}, {} old chunks deleted)",
                filename,
                docId,
                version,
                written.published(),
                index.tableName(),
                written.retired());
        return entry;
    }

    /**
     * True when the manifest already describes this exact file for this index and the vectors are all there. If the
     * stored chunk count no longer matches (a crash, a manual delete), the file is ingested again.
     */
    private boolean isUnchanged(ManifestEntry previous, String checksum, VectorIndex index) {
        return previous.checksum().equals(checksum)
                && index.embeddingModel().equals(previous.embeddingModel())
                && chunkQueries.countByDocId(index, previous.docId()) == previous.chunkCount();
    }

    static String nextVersion(String previous) {
        try {
            return String.valueOf(Integer.parseInt(previous) + 1);
        } catch (NumberFormatException e) {
            return previous + ".1";
        }
    }

    /** Result of deleting a static document and checking for leftover vectors. */
    public record DeleteResult(int removedChunks, int orphanedVectors) {}

    /** Returns the number of chunks removed and the orphan count after the delete. */
    public DeleteResult delete(String docId) {
        VectorIndex index = stores.activeIndex();
        int count = chunkQueries.countByDocId(index, docId);
        if (count > 0) {
            stores.forIndex(index)
                    .delete(new FilterExpressionBuilder()
                            .eq(MetadataKeys.DOC_ID, docId)
                            .build());
        }
        manifest.deleteByDocId(docId, index.tableName());
        int orphanedVectors = chunkQueries.countOrphans(index);
        log.info("Deleted {} chunks of {}; {} orphaned vectors remain", count, docId, orphanedVectors);
        return new DeleteResult(count, orphanedVectors);
    }

    static String docIdFor(String filename) {
        return "static:" + filename;
    }
}
