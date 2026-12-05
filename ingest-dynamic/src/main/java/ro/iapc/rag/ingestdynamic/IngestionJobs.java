package ro.iapc.rag.ingestdynamic;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ro.iapc.rag.common.MetricNames;

/**
 * In-memory queue for ingestion triggered by the watcher and the webhook (Story 2 Task 3).
 *
 * <p>A job whose key is already waiting (queued or waiting for a retry) is a duplicate and is dropped. A running job
 * doesn't count, because the change that triggered the new job may have come after the running one read its input.
 * A failed job is retried with exponential backoff up to {@code retry-max-attempts}; refusals (blocked URLs, bad input,
 * 4xx answers) are not retried. Every failure is logged with the attempt number.
 *
 * <p>Jobs and their history live in memory, so a restart loses queued retries (docs/open-items.md).
 */
public class IngestionJobs implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(IngestionJobs.class);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(5);
    private static final int HISTORY = 200;

    public enum State {
        QUEUED,
        RUNNING,
        RETRYING,
        DONE,
        FAILED
    }

    /** What {@code GET /jobs} shows for one job. */
    public record JobView(
            String id, String key, String trigger, State state, int attempts, String lastError, Instant updatedAt) {}

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final String key;
        final String trigger;
        final Runnable work;
        State state = State.QUEUED;
        int attempts;
        String lastError;
        Instant updatedAt;

        Job(String key, String trigger, Runnable work, Instant now) {
            this.key = key;
            this.trigger = trigger;
            this.work = work;
            this.updatedAt = now;
        }

        JobView view() {
            return new JobView(id, key, trigger, state, attempts, lastError, updatedAt);
        }
    }

    private final ScheduledExecutorService executor;
    private final int maxAttempts;
    private final Duration initialBackoff;
    private final MeterRegistry meters;
    private final Clock clock;
    private final Map<String, Job> jobs = new LinkedHashMap<>();

    public IngestionJobs(DynamicIngestProperties properties, MeterRegistry meters) {
        this(properties, meters, Clock.systemUTC());
    }

    IngestionJobs(DynamicIngestProperties properties, MeterRegistry meters, Clock clock) {
        this.maxAttempts = properties.retryMaxAttempts();
        this.initialBackoff = properties.retryInitialBackoff();
        this.meters = meters;
        this.clock = clock;
        this.executor = Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "ingest-job");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Queues {@code work} unless a job with the same key is already waiting. Returns the new job, or empty for a
     * duplicate.
     */
    public Optional<JobView> submit(String key, String trigger, Runnable work) {
        Job job;
        synchronized (jobs) {
            for (Job existing : jobs.values()) {
                if (existing.key.equals(key) && (existing.state == State.QUEUED || existing.state == State.RETRYING)) {
                    log.info(
                            "Dropped duplicate job for {} from {}; job {} is still waiting", key, trigger, existing.id);
                    return Optional.empty();
                }
            }
            job = new Job(key, trigger, work, clock.instant());
            jobs.put(job.id, job);
            trimHistory();
        }
        log.info("Queued job {} for {} from {}", job.id, key, trigger);
        executor.execute(() -> run(job));
        return Optional.of(job.view());
    }

    public List<JobView> recent() {
        synchronized (jobs) {
            List<JobView> views = new ArrayList<>(jobs.size());
            for (Job job : jobs.values()) {
                views.add(job.view());
            }
            return views.reversed();
        }
    }

    public Optional<JobView> find(String id) {
        synchronized (jobs) {
            return Optional.ofNullable(jobs.get(id)).map(Job::view);
        }
    }

    /**
     * Wait before retry number {@code failedAttempts}: the initial backoff, doubled for each earlier failure, capped at
     * five minutes.
     */
    static Duration backoff(Duration initial, int failedAttempts) {
        int doublings = Math.max(0, Math.min(failedAttempts - 1, 20));
        Duration wait = initial.multipliedBy(1L << doublings);
        return wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait;
    }

    /** Refusals and bad input won't pass on a retry; network errors, timeouts and 5xx answers may. */
    static boolean retryable(RuntimeException e) {
        if (e instanceof FetchException fetch) {
            return fetch.retryable();
        }
        return !(e instanceof IllegalArgumentException);
    }

    private void run(Job job) {
        update(job, State.RUNNING, null);
        try {
            job.work.run();
            update(job, State.DONE, null);
            log.info("Job {} for {} done after {} attempt(s)", job.id, job.key, job.attempts);
        } catch (RuntimeException e) {
            boolean retry = retryable(e) && job.attempts < maxAttempts;
            if (retry) {
                Duration wait = backoff(initialBackoff, job.attempts);
                update(job, State.RETRYING, e.getMessage());
                log.warn(
                        "Job {} for {} failed on attempt {}/{}: {}. Retrying in {} ms",
                        job.id,
                        job.key,
                        job.attempts,
                        maxAttempts,
                        e.getMessage(),
                        wait.toMillis());
                executor.schedule(() -> run(job), wait.toMillis(), TimeUnit.MILLISECONDS);
            } else {
                update(job, State.FAILED, e.getMessage());
                meters.counter(MetricNames.INGEST_FAILURES, "source_type", "dynamic")
                        .increment();
                log.error(
                        "Job {} for {} failed for good after {} attempt(s): {}",
                        job.id,
                        job.key,
                        job.attempts,
                        e.getMessage(),
                        e);
            }
        }
    }

    private void update(Job job, State state, String error) {
        synchronized (jobs) {
            if (state == State.RUNNING) {
                job.attempts++;
            }
            job.state = state;
            if (error != null) {
                job.lastError = error;
            }
            job.updatedAt = clock.instant();
        }
    }

    private void trimHistory() {
        var it = jobs.entrySet().iterator();
        while (jobs.size() > HISTORY && it.hasNext()) {
            Job oldest = it.next().getValue();
            if (oldest.state == State.DONE || oldest.state == State.FAILED) {
                it.remove();
            }
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
