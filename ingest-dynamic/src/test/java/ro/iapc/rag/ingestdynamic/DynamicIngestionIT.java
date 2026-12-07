package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import ro.iapc.rag.common.MetadataKeys;
import ro.iapc.rag.store.ChunkQueries;
import ro.iapc.rag.store.EmbeddingModelFactory;
import ro.iapc.rag.store.ManifestEntry;
import ro.iapc.rag.store.ManifestRepository;
import ro.iapc.rag.store.RagStoreProperties;
import ro.iapc.rag.store.VectorStoreProvider;
import ro.iapc.rag.testsupport.FakeEmbeddingModel;
import ro.iapc.rag.testsupport.PgvectorTestcontainer;

/**
 * Story 2 end to end against pgvector and a local HTTP server that plays the web, a remote PDF host and the GitHub
 * API. The tests turn off https-only and private-address blocking and allowlist only 127.0.0.1, so they reach that
 * server and nothing else; UrlGuardTest and SafeFetcherTest cover those controls with the defaults on.
 */
@SpringBootTest(
        properties = {
            "eureka.client.enabled=false",
            "rag.dynamic.https-only=false",
            "rag.dynamic.block-private-networks=false",
            "rag.dynamic.allowed-domains=127.0.0.1",
            "rag.dynamic.webhook-secret=" + DynamicIngestionIT.SECRET,
            "rag.dynamic.watch-interval=1h",
            "rag.dynamic.retry-initial-backoff=50ms",
            "rag.dynamic.chunk-size=60",
            "rag.dynamic.chunk-overlap=10"
        })
@AutoConfigureMockMvc
@Import({PgvectorTestcontainer.class, DynamicIngestionIT.Fakes.class})
class DynamicIngestionIT {

    static final String SECRET = "it-secret";

    @TestConfiguration
    static class Fakes {
        @Bean
        EmbeddingModelFactory fakeEmbeddings(RagStoreProperties properties) {
            return model -> new FakeEmbeddingModel(properties.dimensionsOf(model));
        }
    }

    private static final HttpServer SERVER;
    private static final String BASE;
    private static final Path WATCH_DIR;
    private static final AtomicReference<String> VERSIONED = new AtomicReference<>();
    private static final AtomicReference<String> TITLED = new AtomicReference<>();

    private static final String PAGE = """
            <html><head><title>Remote access policy</title><script>track()</script></head><body>
            <nav>Menu entry</nav><div class="cookie-consent">We use cookies</div>
            <main><h1>Remote access</h1><p>Remote access requires a company VPN and MFA.</p></main>
            <footer>Copyright footer</footer></body></html>
            """;

    static {
        try {
            SERVER = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            WATCH_DIR = Files.createTempDirectory("ingest-dynamic-watch");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        BASE = "http://127.0.0.1:" + SERVER.getAddress().getPort();
        SERVER.createContext("/page.html", ex -> respond(ex, 200, "text/html; charset=utf-8", PAGE.getBytes()));
        SERVER.createContext("/handbook.pdf", ex -> respond(ex, 200, "application/pdf", pdf()));
        SERVER.createContext(
                "/versioned.html",
                ex -> respond(ex, 200, "text/html", VERSIONED.get().getBytes()));
        SERVER.createContext(
                "/titled.html", ex -> respond(ex, 200, "text/html", TITLED.get().getBytes()));
        SERVER.createContext(
                "/repos/acme/flaky/contents/docs",
                ex -> respond(ex, 200, "application/json", """
                [{"name":"ok.md","path":"docs/ok.md","type":"file","download_url":"%1$s/raw/faq.md"},
                 {"name":"down.md","path":"docs/down.md","type":"file","download_url":"%1$s/raw/down.md"}]
                """.formatted(BASE).getBytes()));
        SERVER.createContext("/raw/down.md", ex -> respond(ex, 503, "text/plain", "busy".getBytes()));
        SERVER.createContext("/missing", ex -> respond(ex, 404, "text/plain", "gone".getBytes()));
        SERVER.createContext(
                "/repos/acme/handbook/contents/docs",
                ex -> respond(ex, 200, "application/json", """
                [{"name":"setup.md","path":"docs/setup.md","type":"file","download_url":"%1$s/raw/setup.md"},
                 {"name":"logo.png","path":"docs/logo.png","type":"file","download_url":"%1$s/raw/logo.png"},
                 {"name":"guides","path":"docs/guides","type":"dir","download_url":null},
                 {"name":"faq.md","path":"docs/faq.md","type":"file","download_url":"%1$s/raw/faq.md"}]
                """.formatted(BASE).getBytes()));
        // A second copy of the handbook listing, so the null-source test doesn't ingest doc ids that the batch test
        // expects to find new. JUnit doesn't run the methods in source order.
        SERVER.createContext(
                "/repos/acme/blank-url/contents/docs",
                ex -> respond(ex, 200, "application/json", """
                [{"name":"setup.md","path":"docs/setup.md","type":"file","download_url":"%1$s/raw/setup.md"},
                 {"name":"faq.md","path":"docs/faq.md","type":"file","download_url":"%1$s/raw/faq.md"}]
                """.formatted(BASE).getBytes()));
        SERVER.createContext("/raw/setup.md", ex -> respond(ex, 200, "text/plain; charset=utf-8", """
                # Setup
                Install the agent. <script>alert(1)</script>Rotate keys every 90 days.
                """.getBytes()));
        SERVER.createContext(
                "/raw/faq.md", ex -> respond(ex, 200, "text/plain", "# FAQ\nWho owns backups? IT.".getBytes()));
        SERVER.start();
    }

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("rag.dynamic.github-api-url", () -> BASE);
        registry.add("rag.dynamic.watch-dir", WATCH_DIR::toString);
    }

    @AfterAll
    static void stopServer() {
        SERVER.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().add("Content-Type", type);
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] pdf() {
        try {
            return new ClassPathResource("pdfs/multicolumn.pdf").getContentAsByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Autowired
    MockMvcTester mvc;

    @Autowired
    VectorStoreProvider stores;

    @Autowired
    ChunkQueries chunkQueries;

    @Autowired
    ManifestRepository manifest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DropFolderWatcher watcher;

    @Autowired
    IngestionJobs jobs;

    @BeforeEach
    void activeIndex() {
        stores.ensureActiveIndex();
    }

    private String table() {
        return stores.activeIndex().tableName();
    }

    private String metadata(String docId, String key) {
        List<String> values = jdbc.queryForList(
                "select metadata->>'" + key + "' from " + table() + " where metadata->>'doc_id' = ?"
                        + " and metadata->>'is_latest' = 'true'",
                String.class,
                docId);
        return values.isEmpty() ? null : values.getFirst();
    }

    private List<Document> search(String docId, FilterExpressionBuilder.Op versionOrLatest) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        return stores.active()
                .similaritySearch(SearchRequest.builder()
                        .query("passwords must have at least characters")
                        .topK(50)
                        .similarityThresholdAll()
                        .filterExpression(b.and(versionOrLatest, b.eq(MetadataKeys.DOC_ID, docId))
                                .build())
                        .build());
    }

    private static void awaitJob(IngestionJobs jobs, String id) throws InterruptedException {
        assertThat(awaitEnd(jobs, id).state()).isEqualTo(IngestionJobs.State.DONE);
    }

    private static IngestionJobs.JobView awaitEnd(IngestionJobs jobs, String id) throws InterruptedException {
        IngestionJobsTest.await(() -> jobs.find(id)
                .map(j -> j.state() == IngestionJobs.State.DONE || j.state() == IngestionJobs.State.FAILED)
                .orElse(false));
        return jobs.find(id).orElseThrow();
    }

    // Task 1

    @Test
    void ingestsAPageARemotePdfAndRepoDocsAndCarriesOnPastAFailedSource() {
        String body = """
                {"sources":[{"url":"%1$s/page.html"},{"url":"%1$s/handbook.pdf"},
                            {"repo":"acme/handbook","ref":"main","path":"docs"},{"url":"%1$s/missing"}]}
                """.formatted(BASE);

        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat()
                            .extractingPath("$[*].status")
                            .isEqualTo(List.of("INGESTED", "INGESTED", "INGESTED", "INGESTED", "FAILED"));
                    json.assertThat()
                            .extractingPath("$[*].docId")
                            .isEqualTo(Arrays.asList(
                                    "web:" + BASE + "/page.html",
                                    "web:" + BASE + "/handbook.pdf",
                                    "repo:acme/handbook/docs/setup.md",
                                    "repo:acme/handbook/docs/faq.md",
                                    null));
                    json.assertThat().extractingPath("$[4].error").asString().contains("404");
                });

        String page = "web:" + BASE + "/page.html";
        assertThat(metadata(page, MetadataKeys.SOURCE_URL)).isEqualTo(BASE + "/page.html");
        assertThat(Instant.parse(metadata(page, MetadataKeys.FETCHED_AT))).isBeforeOrEqualTo(Instant.now());
        assertThat(metadata(page, MetadataKeys.VALID_FROM)).isNotNull();
        String pageText = String.join(
                " ",
                jdbc.queryForList(
                        "select content from " + table() + " where metadata->>'doc_id' = ?", String.class, page));
        assertThat(pageText)
                .contains("Remote access requires a company VPN and MFA.")
                .doesNotContain("Menu entry", "cookies", "Copyright", "track()");

        assertThat(metadata("web:" + BASE + "/handbook.pdf", MetadataKeys.PAGE)).isEqualTo("1");
        String setup = String.join(
                " ",
                jdbc.queryForList(
                        "select content from " + table() + " where metadata->>'doc_id' = ?",
                        String.class,
                        "repo:acme/handbook/docs/setup.md"));
        assertThat(setup).contains("Rotate keys every 90 days.").doesNotContain("alert");
        assertThat(manifest.findAll())
                .filteredOn(e -> e.docId().startsWith("repo:acme/handbook/"))
                .allSatisfy(e -> assertThat(e.sourceType()).isEqualTo(ManifestEntry.SourceType.DYNAMIC));
    }

    @Test
    void aNullSourceFailsAloneAndABlankUrlBesideARepoCountsAsARepo() {
        String body = """
                {"sources":[null,{"url":"","repo":"acme/blank-url"},{"url":"%s/page.html?from=null-source"}]}
                """.formatted(BASE);

        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$[0].status").isEqualTo("FAILED");
                    json.assertThat().extractingPath("$[0].error").asString().contains("null");
                    json.assertThat().extractingPath("$[1].docId").isEqualTo("repo:acme/blank-url/docs/setup.md");
                    json.assertThat()
                            .extractingPath("$[3].docId")
                            .isEqualTo("web:" + BASE + "/page.html?from=null-source");
                    json.assertThat().extractingPath("$[*].cause").asArray().isEmpty();
                });
    }

    @Test
    void refusesAnEmptyBatch() {
        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sources\":[]}"))
                .hasStatus(400);
    }

    // Task 2

    @Test
    void keepsTheOldVersionAndServesTheLatestByDefault() {
        String docId = "web:" + BASE + "/versioned.html";
        String request = "{\"sources\":[{\"url\":\"" + BASE + "/versioned.html\"}]}";

        VERSIONED.set("<main><p>Passwords must have at least eight characters.</p></main>");
        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$[0].version")
                .isEqualTo("1");

        VERSIONED.set("<main><p>Passwords must have at least twelve characters.</p></main>");
        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$[0].version")
                .isEqualTo("2");

        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$[0].status")
                .isEqualTo("UNCHANGED");

        FilterExpressionBuilder b = new FilterExpressionBuilder();
        List<Document> latest = search(docId, b.eq(MetadataKeys.IS_LATEST, true));
        assertThat(latest).isNotEmpty().allSatisfy(d -> {
            assertThat(d.getText()).contains("twelve");
            assertThat(d.getMetadata()).containsEntry(MetadataKeys.VERSION, "2");
        });

        List<Document> older = search(docId, b.eq(MetadataKeys.VERSION, "1"));
        assertThat(older).isNotEmpty().allSatisfy(d -> {
            assertThat(d.getText()).contains("eight");
            assertThat(d.getMetadata())
                    .containsEntry(MetadataKeys.IS_LATEST, false)
                    .containsKey(MetadataKeys.VALID_FROM);
        });

        assertThat(manifest.findAll())
                .filteredOn(e -> e.docId().equals(docId))
                .extracting(ManifestEntry::version)
                .containsExactlyInAnyOrder("1", "2");
        ManifestRepository.Reconciliation reconciliation = manifest.reconcile(stores.activeIndex(), chunkQueries);
        assertThat(reconciliation.drift()).isZero();
        assertThat(reconciliation.orphanedVectors()).isZero();
    }

    @Test
    void aChangedTitleIsANewVersion() {
        String request = "{\"sources\":[{\"url\":\"" + BASE + "/titled.html\"}]}";

        TITLED.set("<html><head><title>Old title</title></head><body><main><p>Same body.</p></main></body></html>");
        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .bodyJson()
                .extractingPath("$[0].version")
                .isEqualTo("1");

        TITLED.set("<html><head><title>New title</title></head><body><main><p>Same body.</p></main></body></html>");
        assertThat(mvc.post()
                        .uri("/sources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$[0].status").isEqualTo("INGESTED");
                    json.assertThat().extractingPath("$[0].version").isEqualTo("2");
                });
    }

    // Task 3

    @Test
    void aSignedVendorEventIsIngestedOnceAndABadSignatureIs401() throws Exception {
        byte[] event = ("{\"id\":\"evt-42\",\"url\":\"" + BASE + "/page.html?from=webhook\"}")
                .getBytes(StandardCharsets.UTF_8);

        assertThat(mvc.post()
                        .uri("/webhooks/vendor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(event))
                .hasStatus(401);
        assertThat(mvc.post()
                        .uri("/webhooks/vendor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookVerifier.SIGNATURE_HEADER, WebhookVerifier.signatureHeader("wrong", event))
                        .content(event))
                .hasStatus(401);

        var accepted = mvc.post()
                .uri("/webhooks/vendor")
                .contentType(MediaType.APPLICATION_JSON)
                .header(WebhookVerifier.SIGNATURE_HEADER, WebhookVerifier.signatureHeader(SECRET, event))
                .content(event)
                .exchange();
        assertThat(accepted).hasStatus(202);
        String jobId = latestJob(BASE + "/page.html?from=webhook");
        awaitJob(jobs, jobId);
        assertThat(chunkQueries.countByDocId(stores.activeIndex(), "web:" + BASE + "/page.html?from=webhook"))
                .isPositive();

        assertThat(mvc.post()
                        .uri("/webhooks/vendor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookVerifier.SIGNATURE_HEADER, WebhookVerifier.signatureHeader(SECRET, event))
                        .content(event))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("duplicate");
    }

    @Test
    void aSignedEventForABlockedHostIs400() {
        byte[] event = "{\"id\":\"evt-43\",\"url\":\"http://169.254.169.254/latest/meta-data/\"}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(mvc.post()
                        .uri("/webhooks/vendor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookVerifier.SIGNATURE_HEADER, WebhookVerifier.signatureHeader(SECRET, event))
                        .content(event))
                .hasStatus(400);
    }

    @Test
    void aQueuedRepoJobRetriesAFileThatFailedAndThenGivesUp() throws Exception {
        byte[] event = "{\"id\":\"evt-44\",\"repo\":\"acme/flaky\"}".getBytes(StandardCharsets.UTF_8);

        assertThat(mvc.post()
                        .uri("/webhooks/vendor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookVerifier.SIGNATURE_HEADER, WebhookVerifier.signatureHeader(SECRET, event))
                        .content(event))
                .hasStatus(202);

        IngestionJobs.JobView job = awaitEnd(jobs, latestJob("repo:acme/flaky@main/docs"));
        assertThat(job.state()).isEqualTo(IngestionJobs.State.FAILED);
        assertThat(job.attempts()).isEqualTo(5);
        assertThat(job.lastError()).contains("503");
        assertThat(chunkQueries.countByDocId(stores.activeIndex(), "repo:acme/flaky/docs/ok.md"))
                .isPositive();
    }

    @Test
    void theWatcherIngestsUpdatesAndDeletesDroppedFiles() throws Exception {
        Path file = Files.writeString(WATCH_DIR.resolve("notes.md"), "# Notes\nBackups run nightly.");
        String docId = "drop:notes.md";

        watcher.scan();
        awaitJob(jobs, latestJob("ingest:" + docId));
        assertThat(metadata(docId, MetadataKeys.VERSION)).isEqualTo("1");

        Files.writeString(file, "# Notes\nBackups run every hour.");
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(5)));
        watcher.scan();
        awaitJob(jobs, latestJob("ingest:" + docId));
        assertThat(metadata(docId, MetadataKeys.VERSION)).isEqualTo("2");

        Files.delete(file);
        watcher.scan();
        awaitJob(jobs, latestJob("delete:" + docId));
        assertThat(chunkQueries.countByDocId(stores.activeIndex(), docId)).isZero();
        assertThat(manifest.findAll()).noneMatch(e -> e.docId().equals(docId));
    }

    @Test
    void deletingAnUnknownDocumentIs404() {
        assertThat(mvc.delete().uri("/sources?docId=web:https://nowhere.example"))
                .hasStatus(404);
    }

    @Test
    void deletingAStaticDocumentHereIs400() {
        assertThat(mvc.delete().uri("/sources?docId=static:handbook.pdf")).hasStatus(400);
    }

    private String latestJob(String key) {
        return jobs.recent().stream()
                .filter(j -> j.key().equals(key))
                .findFirst()
                .map(IngestionJobs.JobView::id)
                .orElseThrow();
    }
}
