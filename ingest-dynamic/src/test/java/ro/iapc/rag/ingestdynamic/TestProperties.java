package ro.iapc.rag.ingestdynamic;

import java.time.Duration;
import java.util.List;

/** Builds {@link DynamicIngestProperties} for plain unit tests, starting from the production defaults. */
final class TestProperties {

    private String secret = "test-secret";
    private boolean blockPrivate = true;
    private boolean httpsOnly = true;
    private List<String> domains = List.of("docs.example.org");
    private List<String> contentTypes = null;
    private long maxBytes = 10L * 1024 * 1024;
    private Duration readTimeout = Duration.ofSeconds(5);
    private int maxRedirects = 3;
    private String watchDir = "./watch";
    private int maxAttempts = 5;
    private Duration backoff = Duration.ofSeconds(2);
    private Duration dedupeWindow = Duration.ofHours(1);

    static TestProperties defaults() {
        return new TestProperties();
    }

    TestProperties secret(String value) {
        secret = value;
        return this;
    }

    TestProperties blockPrivate(boolean value) {
        blockPrivate = value;
        return this;
    }

    TestProperties httpsOnly(boolean value) {
        httpsOnly = value;
        return this;
    }

    TestProperties domains(String... value) {
        domains = List.of(value);
        return this;
    }

    TestProperties contentTypes(String... value) {
        contentTypes = List.of(value);
        return this;
    }

    TestProperties maxBytes(long value) {
        maxBytes = value;
        return this;
    }

    TestProperties readTimeout(Duration value) {
        readTimeout = value;
        return this;
    }

    TestProperties maxRedirects(int value) {
        maxRedirects = value;
        return this;
    }

    TestProperties watchDir(String value) {
        watchDir = value;
        return this;
    }

    TestProperties retries(int attempts, Duration initialBackoff) {
        maxAttempts = attempts;
        backoff = initialBackoff;
        return this;
    }

    TestProperties dedupeWindow(Duration value) {
        dedupeWindow = value;
        return this;
    }

    DynamicIngestProperties build() {
        return new DynamicIngestProperties(
                secret,
                blockPrivate,
                httpsOnly,
                domains,
                contentTypes,
                maxBytes,
                Duration.ofSeconds(2),
                readTimeout,
                maxRedirects,
                400,
                50,
                null,
                20,
                watchDir,
                Duration.ofSeconds(10),
                maxAttempts,
                backoff,
                dedupeWindow);
    }
}
