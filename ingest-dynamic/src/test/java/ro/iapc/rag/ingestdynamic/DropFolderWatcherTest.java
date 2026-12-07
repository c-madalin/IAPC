package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Story 2 Task 3: the watcher sees added, changed and deleted files and queues one job for each. */
class DropFolderWatcherTest {

    @TempDir
    Path folder;

    private DynamicIngestionService ingestion;
    private IngestionJobs jobs;
    private DropFolderWatcher watcher;

    @BeforeEach
    void setUp() {
        ingestion = mock(DynamicIngestionService.class);
        jobs = mock(IngestionJobs.class);
        when(jobs.submit(anyString(), anyString(), any())).thenReturn(Optional.empty());
        when(ingestion.droppedFileNames()).thenReturn(Set.of());
        watcher = new DropFolderWatcher(
                TestProperties.defaults().watchDir(folder.toString()).build(), ingestion, jobs);
    }

    @Test
    void reportsAddedChangedAndDeletedFiles() throws Exception {
        Path notes = Files.writeString(folder.resolve("notes.md"), "# v1");
        Files.writeString(folder.resolve("ignored.exe"), "MZ");
        Files.writeString(folder.resolve(".hidden.md"), "x");

        DropFolderWatcher.Changes first = watcher.scan();
        assertThat(first.added()).containsExactly(notes);
        verify(jobs).submit(eq("ingest:drop:notes.md"), eq("watcher:added"), any());

        assertThat(watcher.scan().isEmpty()).isTrue();

        Files.writeString(notes, "# v2 with more text");
        Files.setLastModifiedTime(notes, FileTime.from(Instant.now().plusSeconds(5)));
        DropFolderWatcher.Changes second = watcher.scan();
        assertThat(second.changed()).containsExactly(notes);
        verify(jobs).submit(eq("ingest:drop:notes.md"), eq("watcher:changed"), any());

        Files.delete(notes);
        DropFolderWatcher.Changes third = watcher.scan();
        assertThat(third.deleted()).containsExactly("notes.md");
        verify(jobs).submit(eq("delete:drop:notes.md"), eq("watcher:deleted"), any());
    }

    @Test
    void treatsFilesRemovedWhileTheServiceWasDownAsDeleted() {
        when(ingestion.droppedFileNames()).thenReturn(Set.of("old.pdf"));

        assertThat(watcher.scan().deleted()).containsExactly("old.pdf");
        verify(jobs).submit(eq("delete:drop:old.pdf"), eq("watcher:deleted"), any());
    }

    @Test
    void aFileThatGrowsPastTheLimitIsSkippedButNotDeleted() throws Exception {
        DropFolderWatcher small = new DropFolderWatcher(
                TestProperties.defaults()
                        .watchDir(folder.toString())
                        .maxBytes(20)
                        .build(),
                ingestion,
                jobs);
        Path notes = Files.writeString(folder.resolve("notes.md"), "# short");
        assertThat(small.scan().added()).containsExactly(notes);

        Files.writeString(notes, "# now well over the twenty byte limit");
        Files.setLastModifiedTime(notes, FileTime.from(Instant.now().plusSeconds(5)));
        assertThat(small.scan().isEmpty()).isTrue();
        verify(jobs, never()).submit(eq("delete:drop:notes.md"), anyString(), any());
    }

    @Test
    void anOversizedFileListedInTheManifestIsNotDeletedOnTheFirstScan() throws Exception {
        when(ingestion.droppedFileNames()).thenReturn(Set.of("big.md"));
        Files.writeString(folder.resolve("big.md"), "x".repeat(64));
        DropFolderWatcher small = new DropFolderWatcher(
                TestProperties.defaults()
                        .watchDir(folder.toString())
                        .maxBytes(20)
                        .build(),
                ingestion,
                jobs);

        assertThat(small.scan().isEmpty()).isTrue();
        verify(jobs, never()).submit(anyString(), anyString(), any());
    }

    @Test
    void doesNothingWhenTheFolderIsMissing() {
        DropFolderWatcher missing = new DropFolderWatcher(
                TestProperties.defaults()
                        .watchDir(folder.resolve("absent").toString())
                        .build(),
                ingestion,
                jobs);

        assertThat(missing.scan().isEmpty()).isTrue();
        verify(jobs, never()).submit(anyString(), anyString(), any());
    }
}
