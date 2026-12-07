package ro.iapc.rag.ingestdynamic;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings under {@code rag.dynamic}. docs/configuration.md lists the environment variables.
 *
 * @param webhookSecret HMAC-SHA256 key shared with the vendor; blank rejects every webhook call
 * @param blockPrivateNetworks refuse loopback, private, link-local and metadata addresses; only tests turn it off
 * @param httpsOnly refuse plain {@code http} URLs, redirects included
 * @param allowedDomains exact host names a URL may point at, compared in lowercase
 * @param allowedContentTypes media types accepted from a response, without parameters
 * @param maxBytes largest response body read; a longer body fails the fetch
 * @param maxRedirects redirects followed per fetch, each one checked like the first URL
 * @param githubApiUrl base of the GitHub REST API, used to list a repository folder
 * @param repoMaxFiles most files ingested from one repository folder
 * @param watchDir drop folder the watcher polls
 * @param watchInterval time between two scans of the drop folder
 * @param retryMaxAttempts tries per job, the first one included
 * @param retryInitialBackoff wait before the second try; it doubles after each failure
 * @param dedupeWindow how long a webhook event id or job key counts as already seen
 */
@ConfigurationProperties("rag.dynamic")
public record DynamicIngestProperties(
        String webhookSecret,
        Boolean blockPrivateNetworks,
        Boolean httpsOnly,
        List<String> allowedDomains,
        List<String> allowedContentTypes,
        Long maxBytes,
        Duration connectTimeout,
        Duration readTimeout,
        Integer maxRedirects,
        Integer chunkSize,
        Integer chunkOverlap,
        String githubApiUrl,
        Integer repoMaxFiles,
        String watchDir,
        Duration watchInterval,
        Integer retryMaxAttempts,
        Duration retryInitialBackoff,
        Duration dedupeWindow) {

    public DynamicIngestProperties {
        webhookSecret = webhookSecret == null ? "" : webhookSecret;
        blockPrivateNetworks = blockPrivateNetworks == null || blockPrivateNetworks;
        httpsOnly = httpsOnly == null || httpsOnly;
        allowedDomains = lowercase(allowedDomains);
        allowedContentTypes = allowedContentTypes == null
                ? List.of("text/html", "application/pdf", "text/markdown", "text/plain", "application/json")
                : lowercase(allowedContentTypes);
        maxBytes = positive(maxBytes, 10L * 1024 * 1024);
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
        readTimeout = readTimeout == null ? Duration.ofSeconds(20) : readTimeout;
        maxRedirects = maxRedirects == null || maxRedirects < 0 ? 3 : maxRedirects;
        chunkSize = positive(chunkSize, 400);
        chunkOverlap = chunkOverlap == null || chunkOverlap < 0 ? 50 : chunkOverlap;
        if (chunkOverlap >= chunkSize) {
            throw new IllegalArgumentException("chunk-overlap must be smaller than chunk-size");
        }
        githubApiUrl = githubApiUrl == null ? "https://api.github.com" : githubApiUrl.replaceAll("/+$", "");
        repoMaxFiles = positive(repoMaxFiles, 20);
        watchDir = watchDir == null ? "./watch" : watchDir;
        watchInterval = watchInterval == null ? Duration.ofSeconds(10) : watchInterval;
        retryMaxAttempts = positive(retryMaxAttempts, 5);
        retryInitialBackoff = retryInitialBackoff == null ? Duration.ofSeconds(2) : retryInitialBackoff;
        dedupeWindow = dedupeWindow == null ? Duration.ofHours(1) : dedupeWindow;
    }

    private static List<String> lowercase(List<String> values) {
        return values == null
                ? List.of()
                : values.stream()
                        .map(String::strip)
                        .filter(v -> !v.isEmpty())
                        .map(v -> v.toLowerCase(Locale.ROOT))
                        .toList();
    }

    private static <T extends Number> T positive(T value, T fallback) {
        return value == null || value.longValue() <= 0 ? fallback : value;
    }
}
