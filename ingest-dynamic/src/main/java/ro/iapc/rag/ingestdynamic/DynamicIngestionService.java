package ro.iapc.rag.ingestdynamic;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;
import ro.iapc.rag.common.MetadataKeys;
import ro.iapc.rag.common.MetricNames;
import ro.iapc.rag.ingest.Checksums;
import ro.iapc.rag.ingest.ChunkMetadata;
import ro.iapc.rag.ingest.PdfChunker;
import ro.iapc.rag.ingest.TextChunker;
import ro.iapc.rag.store.ChunkQueries;
import ro.iapc.rag.store.ChunkWriter;
import ro.iapc.rag.store.ManifestEntry;
import ro.iapc.rag.store.ManifestRepository;
import ro.iapc.rag.store.VectorIndex;
import ro.iapc.rag.store.VectorStoreProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ingests web pages, remote files, repository docs and dropped files (Story 2 Tasks 1 and 2).
 *
 * <p>Every new version keeps the old chunks: {@link ChunkWriter.Retire#FLAG} marks them {@code is_latest=false}, and
 * each version gets its own manifest row. A source whose cleaned content has the same checksum as the latest version
 * is skipped. The checksum covers the cleaned text, not the raw HTML, so a page that only changes a timestamp or a
 * CSRF token doesn't produce a new version.
 */
@Service
public class DynamicIngestionService {

    private static final Logger log = LoggerFactory.getLogger(DynamicIngestionService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SOURCE_TYPE = "dynamic";

    /** What happened to one source. */
    public enum Status {
        INGESTED,
        UNCHANGED,
        DELETED,
        FAILED
    }

    /**
     * Outcome for one source. {@code error} and {@code cause} are set only for {@code FAILED}. {@code cause} stays out
     * of the JSON. {@link #ingestOrThrow} rethrows it so the job queue can decide whether to retry.
     */
    public record Result(
            String source,
            String docId,
            String version,
            Status status,
            int chunks,
            String error,
            @JsonIgnore RuntimeException cause) {

        Result(String source, String docId, String version, Status status, int chunks) {
            this(source, docId, version, status, chunks, null, null);
        }

        static Result failed(String source, String docId, RuntimeException cause) {
            return new Result(source, docId, null, Status.FAILED, 0, cause.getMessage(), cause);
        }
    }

    /** Fetched or read content, ready to chunk. {@code text} is null for a PDF. */
    record Content(
            String docId, String source, URI sourceUrl, Instant fetchedAt, byte[] pdf, String text, String title) {}

    private final SafeFetcher fetcher;
    private final VectorStoreProvider stores;
    private final ChunkQueries chunkQueries;
    private final ChunkWriter chunkWriter;
    private final ManifestRepository manifest;
    private final DynamicIngestProperties properties;
    private final MeterRegistry meters;
    /** One lock per document, so two jobs for the same document can't both claim the next version. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public DynamicIngestionService(
            SafeFetcher fetcher,
            VectorStoreProvider stores,
            ChunkQueries chunkQueries,
            ChunkWriter chunkWriter,
            ManifestRepository manifest,
            DynamicIngestProperties properties,
            MeterRegistry meters) {
        this.fetcher = fetcher;
        this.stores = stores;
        this.chunkQueries = chunkQueries;
        this.chunkWriter = chunkWriter;
        this.manifest = manifest;
        this.properties = properties;
        this.meters = meters;
    }

    /** Ingests each source in turn. A failing source is logged and reported, and the rest still run. */
    public List<Result> ingestAll(List<SourceSpec> sources) {
        List<Result> results = new ArrayList<>();
        for (SourceSpec source : sources) {
            String label = source == null ? "null source" : source.describe();
            try {
                if (source == null) {
                    throw new IllegalArgumentException("a source must be an object with url or repo, got null");
                }
                results.addAll(ingest(source));
            } catch (RuntimeException e) {
                failed(label, e);
                results.add(Result.failed(label, null, e));
            }
        }
        long failures =
                results.stream().filter(r -> r.status() == Status.FAILED).count();
        log.info("Batch of {} sources done: {} results, {} failed", sources.size(), results.size(), failures);
        return results;
    }

    /** Ingests one source. Throws when it fails, so the job queue can retry it. */
    public List<Result> ingest(SourceSpec source) {
        source.validate();
        if (source.url() != null) {
            return List.of(ingestUrl(URI.create(source.url().strip())));
        }
        return ingestRepo(source.repo(), source.refOrDefault(), source.pathOrDefault());
    }

    /**
     * Ingests one source for a queued job. A repository ingestion reports failed files instead of throwing, so this
     * rethrows the first retryable failure, or else the first failure, and the queue retries or fails the job. Files
     * that already succeeded come back {@code UNCHANGED} on the retry.
     */
    public List<Result> ingestOrThrow(SourceSpec source) {
        List<Result> results = ingest(source);
        List<RuntimeException> causes = results.stream()
                .filter(r -> r.status() == Status.FAILED)
                .map(Result::cause)
                .toList();
        if (!causes.isEmpty()) {
            throw causes.stream().filter(IngestionJobs::retryable).findFirst().orElse(causes.getFirst());
        }
        return results;
    }

    public Result ingestUrl(URI url) {
        SafeFetcher.Fetched fetched = fetcher.fetch(url);
        String docId = DocIds.web(url);
        return store(toContent(docId, DocIds.normalize(url), fetched));
    }

    /**
     * Lists {@code path} in the repository through the GitHub contents API and ingests each Markdown or text file in it,
     * up to {@code repo-max-files}. A path that names a single file ingests that file. Failed files are reported, not
     * thrown, so one bad file doesn't hide the others.
     */
    public List<Result> ingestRepo(String repo, String ref, String path) {
        DocIds.checkRepo(repo);
        URI listing = UriComponentsBuilder.fromUriString(properties.githubApiUrl())
                .pathSegment("repos")
                .path("/" + repo + "/contents/")
                .path(path.replaceAll("^/+", ""))
                .queryParam("ref", ref)
                .build()
                .encode()
                .toUri();
        JsonNode entries = JSON.readTree(fetcher.fetch(listing).text());
        List<JsonNode> files = new ArrayList<>();
        for (JsonNode entry : entries.isArray() ? entries : List.of(entries)) {
            String name = entry.path("name").asString("");
            if ("file".equals(entry.path("type").asString("")) && isDoc(name)) {
                files.add(entry);
            }
        }
        if (files.size() > properties.repoMaxFiles()) {
            log.warn(
                    "{}/{} has {} doc files; ingesting the first {} (rag.dynamic.repo-max-files)",
                    repo,
                    path,
                    files.size(),
                    properties.repoMaxFiles());
            files = files.subList(0, properties.repoMaxFiles());
        }
        List<Result> results = new ArrayList<>();
        for (JsonNode file : files) {
            String filePath = file.path("path").asString();
            String docId = DocIds.repo(repo, filePath);
            String source = repo + "/" + filePath;
            try {
                URI download = URI.create(file.path("download_url").asString());
                results.add(store(toContent(docId, source, fetcher.fetch(download))));
            } catch (RuntimeException e) {
                failed(source, e);
                results.add(Result.failed(source, docId, e));
            }
        }
        log.info("Repository {} at {} path {}: {} doc files processed", repo, ref, path, results.size());
        return results;
    }

    /** Ingests a file from the drop folder. Called by the watcher. */
    public Result ingestFile(Path file) {
        String name = file.getFileName().toString();
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            // Deleted since the watcher queued it. The delete job handles that, so a retry would only fail again.
            throw new IllegalArgumentException(name + " is no longer in the drop folder", e);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        Instant now = Instant.now();
        String lower = name.toLowerCase(Locale.ROOT);
        Content content;
        if (lower.endsWith(".pdf")) {
            content = new Content(DocIds.drop(name), name, null, now, bytes, null, null);
        } else if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            ContentSanitizer.Clean clean = ContentSanitizer.html(new String(bytes, StandardCharsets.UTF_8), "");
            content = new Content(DocIds.drop(name), name, null, now, null, clean.text(), clean.title());
        } else {
            content = new Content(
                    DocIds.drop(name),
                    name,
                    null,
                    now,
                    null,
                    ContentSanitizer.markdown(new String(bytes, StandardCharsets.UTF_8)),
                    null);
        }
        return store(content);
    }

    /** Removes every version of the document and its manifest rows. */
    public Result delete(String docId) {
        if (!DocIds.isDynamic(docId)) {
            throw new IllegalArgumentException(
                    "only dynamic documents (web:, repo:, drop:) can be deleted here, got " + docId);
        }
        synchronized (lockFor(docId)) {
            VectorIndex index = stores.activeIndex();
            int count = chunkQueries.countByDocId(index, docId);
            if (count > 0) {
                stores.forIndex(index)
                        .delete(new FilterExpressionBuilder()
                                .eq(MetadataKeys.DOC_ID, docId)
                                .build());
            }
            manifest.deleteByDocId(docId, index.tableName());
            log.info("Deleted {} chunks of {} (every version)", count, docId);
            return new Result(docId, docId, null, Status.DELETED, count);
        }
    }

    /** Names of the drop-folder files that have chunks in the active index, from the manifest. */
    public Set<String> droppedFileNames() {
        String table = stores.activeIndex().tableName();
        Set<String> names = new HashSet<>();
        for (ManifestEntry entry : manifest.findAll()) {
            if (entry.tableName().equals(table) && entry.docId().startsWith(DocIds.drop(""))) {
                names.add(entry.docId().substring(DocIds.drop("").length()));
            }
        }
        return names;
    }

    static boolean isDoc(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt");
    }

    private Content toContent(String docId, String source, SafeFetcher.Fetched fetched) {
        return switch (fetched.mediaType()) {
            case "application/pdf" ->
                new Content(docId, source, fetched.url(), fetched.fetchedAt(), fetched.body(), null, null);
            case "text/html" -> {
                ContentSanitizer.Clean clean =
                        ContentSanitizer.html(fetched.text(), fetched.url().toString());
                yield new Content(docId, source, fetched.url(), fetched.fetchedAt(), null, clean.text(), clean.title());
            }
            case "text/markdown", "text/plain" ->
                new Content(
                        docId,
                        source,
                        fetched.url(),
                        fetched.fetchedAt(),
                        null,
                        ContentSanitizer.markdown(fetched.text()),
                        null);
            default -> throw new BlockedUrlException("cannot ingest content type " + fetched.mediaType());
        };
    }

    Result store(Content content) {
        synchronized (lockFor(content.docId())) {
            VectorIndex index = stores.activeIndex();
            // The checksum covers the text that gets chunked, title included, so a changed title is a new version.
            String text = content.pdf() != null ? null : indexedText(content);
            String checksum = content.pdf() != null
                    ? Checksums.sha256(content.pdf())
                    : Checksums.sha256(text.getBytes(StandardCharsets.UTF_8));

            Optional<ManifestEntry> previous = manifest.findLatest(content.docId(), index.tableName());
            if (previous.isPresent()
                    && previous.get().checksum().equals(checksum)
                    && previous.get().embeddingModel().equals(index.embeddingModel())) {
                log.info(
                        "Skipped {}: unchanged since version {}",
                        content.docId(),
                        previous.get().version());
                return new Result(
                        content.source(),
                        content.docId(),
                        previous.get().version(),
                        Status.UNCHANGED,
                        previous.get().chunkCount());
            }
            String version = previous.map(p -> nextVersion(p.version())).orElse("1");

            List<Document> chunks = chunk(content, text);
            new ChunkMetadata(content.docId(), version, content.source(), checksum, index.embeddingModel())
                    .applyTo(chunks);
            for (Document chunk : chunks) {
                Map<String, Object> metadata = chunk.getMetadata();
                metadata.put(MetadataKeys.FETCHED_AT, content.fetchedAt().toString());
                metadata.put(MetadataKeys.VALID_FROM, content.fetchedAt().toString());
                if (content.sourceUrl() != null) {
                    metadata.put(MetadataKeys.SOURCE_URL, content.sourceUrl().toString());
                }
            }

            ChunkWriter.Result written = chunkWriter.write(index, content.docId(), chunks, ChunkWriter.Retire.FLAG);
            manifest.upsert(new ManifestEntry(
                    content.docId(),
                    version,
                    content.source(),
                    ManifestEntry.SourceType.DYNAMIC,
                    checksum,
                    index.embeddingModel(),
                    index.tableName(),
                    chunks.size(),
                    null));
            meters.counter(MetricNames.INGESTED_CHUNKS, "source_type", SOURCE_TYPE)
                    .increment(chunks.size());
            log.info(
                    "Ingested {} as {} version {} ({} chunks into {}, {} older chunks kept with is_latest=false)",
                    content.source(),
                    content.docId(),
                    version,
                    written.published(),
                    index.tableName(),
                    written.retired());
            return new Result(content.source(), content.docId(), version, Status.INGESTED, chunks.size());
        }
    }

    /** The page title, unless the text already starts with it, followed by the text. */
    private static String indexedText(Content content) {
        return content.title() == null
                        || content.title().isBlank()
                        || content.text().startsWith(content.title())
                ? content.text()
                : content.title() + "\n\n" + content.text();
    }

    private List<Document> chunk(Content content, String text) {
        if (content.pdf() != null) {
            ByteArrayResource pdf = new ByteArrayResource(content.pdf(), content.source());
            return new PdfChunker(properties.chunkSize(), properties.chunkOverlap()).chunk(pdf);
        }
        List<String> pieces = new TextChunker(properties.chunkSize(), properties.chunkOverlap()).split(text);
        if (pieces.isEmpty()) {
            throw new IllegalStateException("No text left in " + content.source() + " after cleanup");
        }
        List<Document> chunks = new ArrayList<>();
        for (int i = 0; i < pieces.size(); i++) {
            Map<String, Object> metadata = new HashMap<>();
            metadata.put(MetadataKeys.CHUNK_INDEX, i);
            chunks.add(Document.builder().text(pieces.get(i)).metadata(metadata).build());
        }
        return chunks;
    }

    private void failed(String source, RuntimeException e) {
        meters.counter(MetricNames.INGEST_FAILURES, "source_type", SOURCE_TYPE).increment();
        if (e instanceof BlockedUrlException || e instanceof IllegalArgumentException) {
            log.warn("Refused {}: {}", source, e.getMessage());
        } else {
            log.error("Failed to ingest {}", source, e);
        }
    }

    private Object lockFor(String docId) {
        return locks.computeIfAbsent(docId, id -> new Object());
    }

    static String nextVersion(String previous) {
        try {
            return String.valueOf(Integer.parseInt(previous) + 1);
        } catch (NumberFormatException e) {
            return previous + ".1";
        }
    }
}
