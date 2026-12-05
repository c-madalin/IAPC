package ro.iapc.rag.ingestdynamic;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.util.Timeout;

/**
 * Fetches one URL under the Task 4 controls: {@link UrlGuard} on the URL and on every redirect hop, DNS resolved once
 * through the guard, connect and read timeouts, a byte limit on the body as read (a missing or false
 * {@code Content-Length} doesn't get past it) and a content-type allowlist.
 *
 * <p>The HTTP client is private to this class. It follows no redirects itself, keeps no cookies and ignores proxy
 * settings from the environment.
 */
public class SafeFetcher implements AutoCloseable {

    /** One fetched body. {@code url} is the final URL after redirects. */
    public record Fetched(URI url, String mediaType, Charset charset, byte[] body, Instant fetchedAt) {

        public String text() {
            return new String(body, charset);
        }
    }

    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final int BUFFER = 8192;

    private final UrlGuard guard;
    private final Set<String> allowedContentTypes;
    private final long maxBytes;
    private final int maxRedirects;
    private final Duration readTimeout;
    private final Clock clock;
    private final CloseableHttpClient client;

    public SafeFetcher(DynamicIngestProperties properties, UrlGuard guard) {
        this(properties, guard, Clock.systemUTC());
    }

    SafeFetcher(DynamicIngestProperties properties, UrlGuard guard, Clock clock) {
        this.guard = guard;
        this.allowedContentTypes = Set.copyOf(properties.allowedContentTypes());
        this.maxBytes = properties.maxBytes();
        this.maxRedirects = properties.maxRedirects();
        this.readTimeout = properties.readTimeout();
        this.clock = clock;
        DnsResolver checkedDns = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                return guard.resolve(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        this.client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(checkedDns)
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.of(properties.connectTimeout()))
                                .setSocketTimeout(Timeout.of(properties.readTimeout()))
                                .build())
                        .build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setRedirectsEnabled(false)
                        .setResponseTimeout(Timeout.of(properties.readTimeout()))
                        .build())
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableAuthCaching()
                .setUserAgent("iapc-ingest-dynamic/0.1")
                .build();
    }

    /**
     * Fetches {@code url}, following up to {@code max-redirects} redirects. Throws {@link BlockedUrlException} when a
     * control refuses the URL or the response, and {@link FetchException} for network errors and non-2xx statuses.
     */
    public Fetched fetch(URI url) {
        URI current = url;
        for (int hop = 0; hop <= maxRedirects; hop++) {
            guard.checkUrl(current);
            Hop result = execute(current);
            if (result.fetched() != null) {
                return result.fetched();
            }
            current = current.resolve(result.location());
        }
        throw new BlockedUrlException("more than " + maxRedirects + " redirects starting at " + url);
    }

    private record Hop(Fetched fetched, URI location) {}

    private Hop execute(URI url) {
        HttpGet get = new HttpGet(url);
        get.setHeader(HttpHeaders.ACCEPT, String.join(", ", allowedContentTypes));
        try {
            return client.execute(get, response -> {
                try {
                    return handle(url, response);
                } catch (RuntimeException e) {
                    // Drops the connection, so closing the response doesn't read the rest of an oversized body.
                    get.cancel();
                    throw e;
                }
            });
        } catch (BlockedUrlException | FetchException e) {
            throw e;
        } catch (UnknownHostException e) {
            throw new FetchException("unknown host " + url.getHost(), e, false);
        } catch (IOException e) {
            throw new FetchException("fetching " + url + " failed: " + e.getMessage(), e, true);
        }
    }

    private Hop handle(URI url, ClassicHttpResponse response) throws IOException {
        int status = response.getCode();
        if (REDIRECTS.contains(status)) {
            Header location = response.getFirstHeader(HttpHeaders.LOCATION);
            if (location == null || location.getValue().isBlank()) {
                throw new FetchException(url + " answered " + status + " without a Location header", null, false);
            }
            try {
                return new Hop(null, URI.create(location.getValue().strip()));
            } catch (IllegalArgumentException e) {
                throw new BlockedUrlException("invalid redirect target from " + url);
            }
        }
        if (status < 200 || status > 299) {
            // 5xx and 429 may pass; other 4xx won't change on a retry.
            boolean retryable = status >= 500 || status == 429;
            throw new FetchException(url + " answered " + status, null, retryable);
        }
        HttpEntity entity = response.getEntity();
        if (entity == null) {
            throw new FetchException(url + " returned no body", null, false);
        }
        ContentType contentType = parse(entity.getContentType());
        String mediaType =
                contentType == null ? null : contentType.getMimeType().toLowerCase(Locale.ROOT);
        if (mediaType == null || !allowedContentTypes.contains(mediaType)) {
            throw new BlockedUrlException("content type " + mediaType + " from " + url
                    + " is not allowed (rag.dynamic.allowed-content-types)");
        }
        if (entity.getContentLength() > maxBytes) {
            throw new BlockedUrlException(
                    url + " declares " + entity.getContentLength() + " bytes, over the limit of " + maxBytes);
        }
        byte[] body;
        try (InputStream in = entity.getContent()) {
            body = readLimited(url, in);
        }
        Charset charset = contentType.getCharset() == null ? StandardCharsets.UTF_8 : contentType.getCharset();
        return new Hop(new Fetched(url, mediaType, charset, body, clock.instant()), null);
    }

    /** Reads at most {@code maxBytes}, and gives up when the whole body takes longer than the read timeout. */
    private byte[] readLimited(URI url, InputStream in) throws IOException {
        long deadline = System.nanoTime() + readTimeout.toNanos();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[BUFFER];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new BlockedUrlException(url + " sent more than the limit of " + maxBytes + " bytes");
            }
            if (System.nanoTime() > deadline) {
                throw new FetchException(url + " took longer than " + readTimeout + " to send its body", null, true);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static ContentType parse(String value) {
        try {
            return value == null ? null : ContentType.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void close() {
        try {
            client.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
