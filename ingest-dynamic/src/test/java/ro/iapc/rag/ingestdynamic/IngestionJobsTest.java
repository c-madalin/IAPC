package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import ro.iapc.rag.common.MetricNames;

/** Story 2 Task 3: retries with backoff, de-duplication and failure visibility. */
class IngestionJobsTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10 s");
            }
            Thread.sleep(20);
        }
    }

    @Test
    void backoffDoublesAndIsCapped() {
        Duration initial = Duration.ofSeconds(2);
        assertThat(IngestionJobs.backoff(initial, 1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(IngestionJobs.backoff(initial, 2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(IngestionJobs.backoff(initial, 4)).isEqualTo(Duration.ofSeconds(16));
        assertThat(IngestionJobs.backoff(initial, 30)).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void retriesAFailingJobUntilItSucceeds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (IngestionJobs jobs = new IngestionJobs(
                TestProperties.defaults().retries(5, Duration.ofMillis(20)).build(), meters)) {
            String id = jobs.submit("web:https://docs.example.org", "test", () -> {
                        if (calls.incrementAndGet() < 3) {
                            throw new FetchException("connection reset", null, true);
                        }
                    })
                    .orElseThrow()
                    .id();

            await(() -> jobs.find(id).orElseThrow().state() == IngestionJobs.State.DONE);
            assertThat(jobs.find(id).orElseThrow().attempts()).isEqualTo(3);
            assertThat(jobs.find(id).orElseThrow().lastError()).isEqualTo("connection reset");
        }
    }

    @Test
    void givesUpAfterTheLastAttemptAndCountsTheFailure() throws Exception {
        try (IngestionJobs jobs = new IngestionJobs(
                TestProperties.defaults().retries(3, Duration.ofMillis(10)).build(), meters)) {
            String id = jobs.submit("k", "test", () -> {
                        throw new IllegalStateException("ollama down");
                    })
                    .orElseThrow()
                    .id();

            await(() -> jobs.find(id).orElseThrow().state() == IngestionJobs.State.FAILED);
            assertThat(jobs.find(id).orElseThrow().attempts()).isEqualTo(3);
            assertThat(meters.counter(MetricNames.INGEST_FAILURES, "source_type", "dynamic")
                            .count())
                    .isEqualTo(1);
        }
    }

    @Test
    void doesNotRetryARefusal() throws Exception {
        try (IngestionJobs jobs = new IngestionJobs(
                TestProperties.defaults().retries(5, Duration.ofMillis(10)).build(), meters)) {
            String id = jobs.submit("k", "test", () -> {
                        throw new BlockedUrlException("host is not on the allowlist");
                    })
                    .orElseThrow()
                    .id();

            await(() -> jobs.find(id).orElseThrow().state() == IngestionJobs.State.FAILED);
            assertThat(jobs.find(id).orElseThrow().attempts()).isEqualTo(1);
        }
    }

    @Test
    void dropsADuplicateWhileTheFirstJobIsStillWaiting() throws Exception {
        try (IngestionJobs jobs = new IngestionJobs(
                TestProperties.defaults().retries(5, Duration.ofMinutes(1)).build(), meters)) {
            String id = jobs.submit("drop:a.md", "watcher:changed", () -> {
                        throw new FetchException("timeout", null, true);
                    })
                    .orElseThrow()
                    .id();
            await(() -> jobs.find(id).orElseThrow().state() == IngestionJobs.State.RETRYING);

            assertThat(jobs.submit("drop:a.md", "watcher:changed", () -> {})).isEmpty();
            assertThat(jobs.submit("drop:b.md", "watcher:added", () -> {})).isPresent();
        }
    }
}
