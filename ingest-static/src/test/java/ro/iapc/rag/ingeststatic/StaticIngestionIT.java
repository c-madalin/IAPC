package ro.iapc.rag.ingeststatic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import ro.iapc.rag.common.MetadataKeys;
import ro.iapc.rag.common.api.Chunk;
import ro.iapc.rag.ingest.PdfChunker;
import ro.iapc.rag.store.ChunkQueries;
import ro.iapc.rag.store.EmbeddingModelFactory;
import ro.iapc.rag.store.ManifestEntry;
import ro.iapc.rag.store.ManifestRepository;
import ro.iapc.rag.store.RagStoreProperties;
import ro.iapc.rag.store.VectorIndex;
import ro.iapc.rag.store.VectorStoreProvider;
import ro.iapc.rag.testsupport.FakeEmbeddingModel;
import ro.iapc.rag.testsupport.PgvectorTestcontainer;

/**
 * Story 1 end to end: the test sample set in {@code src/test/resources/sample-set} (a handbook PDF plus the table and
 * multi-column fixtures) goes in, a changed file replaces the old one, a failed update changes nothing, and a delete
 * leaves no orphans. The fixtures live here, not in {@code ./resources}, because the running stack ingests that
 * folder and the fixtures' password rules outranked the handbook in the eval.
 */
@SpringBootTest(properties = {"eureka.client.enabled=false", "rag.ingest.resources=classpath:sample-set/*.pdf"})
@AutoConfigureMockMvc
@Import({PgvectorTestcontainer.class, StaticIngestionIT.FailingEmbeddings.class})
@DirtiesContext
class StaticIngestionIT {

    static final AtomicBoolean EMBEDDING_FAILS = new AtomicBoolean();

    @TestConfiguration
    static class FailingEmbeddings {
        @Bean
        @Primary
        EmbeddingModelFactory switchableEmbeddings(RagStoreProperties properties) {
            return model -> new FakeEmbeddingModel(properties.dimensionsOf(model)) {
                @Override
                public EmbeddingResponse call(EmbeddingRequest request) {
                    if (EMBEDDING_FAILS.get()) {
                        throw new IllegalStateException("ollama down");
                    }
                    return super.call(request);
                }
            };
        }
    }

    private static final Path TABLE_PDF = Path.of("src/test/resources/sample-set/table.pdf");
    private static final Path MULTICOLUMN_PDF = Path.of("src/test/resources/sample-set/multicolumn.pdf");

    @TempDir
    Path tmp;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    PdfIngestionService service;

    @Autowired
    VectorStoreProvider stores;

    @Autowired
    ChunkQueries chunkQueries;

    @Autowired
    ManifestRepository manifest;

    @Autowired
    IngestProperties properties;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void healthyEmbeddings() {
        EMBEDDING_FAILS.set(false);
    }

    private int chunkCount(String docId) {
        return chunkQueries.countByDocId(stores.activeIndex(), docId);
    }

    private FileSystemResource copyOf(Path source, String name) throws IOException {
        Path target = tmp.resolve(name);
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        return new FileSystemResource(target);
    }

    // Task 1

    @Test
    void sampleSetIsIngestedEndToEndWithFullMetadataOnEveryChunk() {
        assertThat(mvc.post().uri("/documents/sync")).hasStatusOk();

        VectorIndex index = stores.activeIndex();
        List<ManifestEntry> entries = manifest.findAll();
        assertThat(entries)
                .extracting(ManifestEntry::source)
                .contains("table.pdf", "multicolumn.pdf", "scope_roles.pdf");
        for (ManifestEntry entry : entries) {
            assertThat(chunkCount(entry.docId()))
                    .as(entry.source())
                    .isEqualTo(entry.chunkCount())
                    .isPositive();
            Chunk first = chunkQueries
                    .byIndexRange(index, entry.docId(), entry.version(), 0, 0)
                    .getFirst();
            assertThat(first.docId()).isEqualTo(entry.docId());
            assertThat(first.version()).isEqualTo(entry.version());
            assertThat(first.source()).isEqualTo(entry.source());
            assertThat(first.page()).isNotNull();
            assertThat(first.chunkIndex()).isZero();
        }
        Integer incomplete = jdbc.queryForObject(
                "select count(*) from " + index.tableName() + " where metadata->>'doc_id' is null"
                        + " or metadata->>'version' is null or metadata->>'source' is null"
                        + " or metadata->>'page' is null or metadata->>'chunk_index' is null"
                        + " or metadata->>'checksum' is null",
                Integer.class);
        assertThat(incomplete).isZero();
    }

    // Task 2

    @Test
    void anUnchangedFileIsSkipped() throws IOException {
        FileSystemResource pdf = copyOf(TABLE_PDF, "unchanged.pdf");
        ManifestEntry first = service.ingest(pdf);
        int chunks = chunkCount(first.docId());

        ManifestEntry second = service.ingest(pdf);

        assertThat(second.version()).isEqualTo("1").isEqualTo(first.version());
        assertThat(second.checksum()).isEqualTo(first.checksum());
        assertThat(chunkCount(first.docId())).isEqualTo(chunks);
    }

    @Test
    void aChangedFileReplacesTheOldChunksWithTheNextVersion() throws IOException {
        FileSystemResource pdf = copyOf(TABLE_PDF, "changing.pdf");
        ManifestEntry v1 = service.ingest(pdf);

        Files.copy(MULTICOLUMN_PDF, pdf.getFile().toPath(), StandardCopyOption.REPLACE_EXISTING);
        ManifestEntry v2 = service.ingest(pdf);

        int expected = new PdfChunker(properties.chunkSize(), properties.chunkOverlap())
                .chunk(pdf)
                .size();
        VectorIndex index = stores.activeIndex();
        assertThat(v2.version()).isEqualTo("2");
        assertThat(v2.checksum()).isNotEqualTo(v1.checksum());
        assertThat(chunkCount(v2.docId())).isEqualTo(expected);
        assertThat(chunkQueries.byIndexRange(index, v2.docId(), "1", 0, 10_000)).isEmpty();
        assertThat(chunkQueries.byIndexRange(index, v2.docId(), "2", 0, 10_000)).hasSize(expected);
        assertThat(manifest.findAll().stream().filter(e -> e.docId().equals(v2.docId())))
                .hasSize(1)
                .allSatisfy(e -> assertThat(e.chunkCount()).isEqualTo(expected));
    }

    @Test
    void aFailureDuringAnUpdateLeavesThePreviousVersionIntact() throws IOException {
        FileSystemResource pdf = copyOf(TABLE_PDF, "failing.pdf");
        ManifestEntry v1 = service.ingest(pdf);
        int before = chunkCount(v1.docId());

        Files.copy(MULTICOLUMN_PDF, pdf.getFile().toPath(), StandardCopyOption.REPLACE_EXISTING);
        EMBEDDING_FAILS.set(true);
        assertThatThrownBy(() -> service.ingest(pdf)).isInstanceOf(RuntimeException.class);
        EMBEDDING_FAILS.set(false);

        VectorIndex index = stores.activeIndex();
        assertThat(chunkCount(v1.docId())).isEqualTo(before);
        assertThat(chunkQueries.byIndexRange(index, v1.docId(), "1", 0, 10_000)).hasSize(before);
        assertThat(manifest.findLatest(v1.docId(), index.tableName())
                        .orElseThrow()
                        .version())
                .isEqualTo("1");
        assertThat(chunkQueries.countOrphans(index)).isZero();
    }

    // Task 3

    @Test
    void deleteRemovesTheDocumentFromSearchAndLeavesNoOrphans() throws IOException {
        FileSystemResource pdf = copyOf(MULTICOLUMN_PDF, "to-delete.pdf");
        ManifestEntry entry = service.ingest(pdf);
        VectorIndex index = stores.activeIndex();
        VectorStore store = stores.forIndex(index);
        SearchRequest search = SearchRequest.builder()
                .query("password twelve characters")
                .topK(50)
                .similarityThresholdAll()
                .build();
        assertThat(store.similaritySearch(search)).anyMatch(doc -> isFrom(doc, entry.docId()));

        assertThat(mvc.delete().uri("/documents/{id}", entry.docId()))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.orphanedVectors")
                .isEqualTo(0);

        assertThat(chunkCount(entry.docId())).isZero();
        assertThat(store.similaritySearch(search)).noneMatch(doc -> isFrom(doc, entry.docId()));
        assertThat(chunkQueries.countOrphans(index)).isZero();
        assertThat(manifest.findLatest(entry.docId(), index.tableName())).isEmpty();
        assertThat(mvc.delete().uri("/documents/{id}", entry.docId())).hasStatus(404);
    }

    private static boolean isFrom(Document doc, String docId) {
        return docId.equals(doc.getMetadata().get(MetadataKeys.DOC_ID));
    }

    // Task 4

    @Test
    void manifestRecordsEachDocumentAndReconcileShowsNoDrift() {
        assertThat(mvc.post().uri("/documents/sync")).hasStatusOk();

        VectorIndex index = stores.activeIndex();
        assertThat(manifest.findAll()).isNotEmpty().allSatisfy(entry -> {
            assertThat(entry.docId()).isNotBlank();
            assertThat(entry.checksum()).isNotBlank();
            assertThat(entry.version()).isNotBlank();
            assertThat(entry.embeddingModel()).isEqualTo(index.embeddingModel());
            assertThat(entry.chunkCount()).isPositive();
        });
        assertThat(mvc.get().uri("/manifest/reconcile"))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.drift")
                .isEqualTo(0);
    }

    @Test
    void reconcileReportsVectorsThatTheManifestDoesNotKnow() throws IOException {
        FileSystemResource pdf = copyOf(TABLE_PDF, "drifting.pdf");
        ManifestEntry entry = service.ingest(pdf);
        VectorIndex index = stores.activeIndex();
        int chunks = chunkCount(entry.docId());

        try {
            manifest.deleteByDocId(entry.docId(), index.tableName());

            ManifestRepository.Reconciliation report = manifest.reconcile(index, chunkQueries);

            assertThat(report.orphanedVectors()).isEqualTo(chunks);
            assertThat(report.drift()).isEqualTo(chunks);
        } finally {
            service.delete(entry.docId());
        }
        assertThat(manifest.reconcile(index, chunkQueries).drift()).isZero();
    }
}
