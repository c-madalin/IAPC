package ro.iapc.rag.ingestdynamic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Polls the drop folder (Story 2 Task 3) and queues an ingestion job for each added or changed file and a delete job
 * for each removed one. The first scan after startup treats every file as added, so unchanged files are skipped by
 * checksum, and treats files that the manifest lists but the folder no longer has as deleted.
 *
 * <p>It compares size and modification time between scans instead of using {@code WatchService}: file events from a
 * folder bind-mounted into a container don't reliably reach the JVM on macOS and Windows. With the default 10-second
 * interval a change is picked up well inside the 30-second target.
 */
public class DropFolderWatcher {

    private static final Logger log = LoggerFactory.getLogger(DropFolderWatcher.class);
    private static final Set<String> EXTENSIONS = Set.of("pdf", "md", "markdown", "txt", "html", "htm");

    /** What a scan found. */
    public record Changes(List<Path> added, List<Path> changed, List<String> deleted) {

        public boolean isEmpty() {
            return added.isEmpty() && changed.isEmpty() && deleted.isEmpty();
        }
    }

    private record Snapshot(long size, long modifiedMillis) {}

    private final Path folder;
    private final long maxBytes;
    private final DynamicIngestionService ingestion;
    private final IngestionJobs jobs;
    private Map<String, Snapshot> known = new HashMap<>();
    private boolean firstScan = true;
    private boolean missingLogged;

    public DropFolderWatcher(
            DynamicIngestProperties properties, DynamicIngestionService ingestion, IngestionJobs jobs) {
        this.folder = Path.of(properties.watchDir()).toAbsolutePath().normalize();
        this.maxBytes = properties.maxBytes();
        this.ingestion = ingestion;
        this.jobs = jobs;
        log.info("Watching {} every {}", folder, properties.watchInterval());
    }

    @Scheduled(
            initialDelayString = "${rag.dynamic.watch-interval:10s}",
            fixedDelayString = "${rag.dynamic.watch-interval:10s}")
    public void poll() {
        try {
            scan();
        } catch (RuntimeException e) {
            log.error("Scanning {} failed", folder, e);
        }
    }

    /** Compares the folder with the last scan and queues a job per change. Public so tests needn't wait. */
    public synchronized Changes scan() {
        if (!Files.isDirectory(folder)) {
            if (!missingLogged) {
                log.warn("Drop folder {} does not exist; nothing to watch", folder);
                missingLogged = true;
            }
            return new Changes(List.of(), List.of(), List.of());
        }
        missingLogged = false;
        Map<String, Snapshot> current = new HashMap<>();
        Map<String, Path> paths = new HashMap<>();
        // Present but not ingested. Kept out of the deletion pass, so growing past the limit doesn't delete the
        // versions already stored.
        Set<String> oversized = new HashSet<>();
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String name = file.getFileName().toString();
                if (!accepts(name)) {
                    continue;
                }
                BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                if (!attributes.isRegularFile()) {
                    continue;
                }
                if (attributes.size() > maxBytes) {
                    log.warn("Skipped {}: {} bytes is over the limit of {}", name, attributes.size(), maxBytes);
                    oversized.add(name);
                    continue;
                }
                current.put(
                        name,
                        new Snapshot(
                                attributes.size(), attributes.lastModifiedTime().toMillis()));
                paths.put(name, file);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot list " + folder, e);
        }

        List<Path> added = current.keySet().stream()
                .filter(name -> !known.containsKey(name))
                .sorted()
                .map(paths::get)
                .toList();
        List<Path> changed = current.entrySet().stream()
                .filter(e ->
                        known.containsKey(e.getKey()) && !known.get(e.getKey()).equals(e.getValue()))
                .map(e -> paths.get(e.getKey()))
                .sorted()
                .toList();
        Set<String> gone = new HashSet<>(known.keySet());
        if (firstScan) {
            // Files removed while the service was down are only in the manifest.
            gone.addAll(ingestion.droppedFileNames());
            firstScan = false;
        }
        gone.removeAll(current.keySet());
        gone.removeAll(oversized);
        List<String> deleted = gone.stream().sorted().toList();
        known = current;

        for (Path file : added) {
            queueIngest(file, "watcher:added");
        }
        for (Path file : changed) {
            queueIngest(file, "watcher:changed");
        }
        for (String name : deleted) {
            String docId = DocIds.drop(name);
            jobs.submit("delete:" + docId, "watcher:deleted", () -> ingestion.delete(docId));
        }
        Changes changes = new Changes(added, changed, deleted);
        if (!changes.isEmpty()) {
            log.info(
                    "Drop folder {}: {} added, {} changed, {} deleted",
                    folder,
                    added.size(),
                    changed.size(),
                    deleted.size());
        }
        return changes;
    }

    private void queueIngest(Path file, String trigger) {
        String docId = DocIds.drop(file.getFileName().toString());
        // Ingest and delete jobs take different keys, so a waiting retry of one never swallows the other as a
        // duplicate.
        jobs.submit("ingest:" + docId, trigger, () -> ingestion.ingestFile(file));
    }

    static boolean accepts(String name) {
        if (name.startsWith(".")) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 && EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }
}
