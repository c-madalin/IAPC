package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Story 2 Task 4 controls that need a real HTTP exchange, against a local server. {@code site.test} and
 * {@code other.test} resolve to 127.0.0.1 through a fake resolver. The guard lets loopback through so the test server
 * is reachable, and keeps every other rule, including the private and metadata address checks.
 */
class SafeFetcherTest {

    private HttpServer server;
    private int port;
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/page", ex -> respond(ex, 200, "text/html; charset=utf-8", "<p>hello</p>"));
        server.createContext("/binary", ex -> respond(ex, 200, "application/octet-stream", "MZ"));
        server.createContext("/no-type", ex -> respond(ex, 200, null, "x"));
        server.createContext("/big", ex -> respond(ex, 200, "text/plain", "x".repeat(5000)));
        server.createContext("/big-chunked", ex -> {
            hits.incrementAndGet();
            ex.getResponseHeaders().add("Content-Type", "text/plain");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                for (int i = 0; i < 100; i++) {
                    out.write("y".repeat(100).getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // The client hangs up once the limit is passed.
            }
        });
        server.createContext("/slow", ex -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 200, "text/plain", "late");
        });
        server.createContext("/to-metadata", ex -> redirect(ex, "http://169.254.169.254/latest/meta-data/"));
        server.createContext("/to-metadata-host", ex -> redirect(ex, "http://metadata.test:" + port + "/page"));
        server.createContext("/to-other", ex -> redirect(ex, "http://other.test:" + port + "/page"));
        server.createContext("/to-https-only", ex -> redirect(ex, "http://site.test:" + port + "/page"));
        server.createContext("/loop", ex -> redirect(ex, "/loop"));
        server.createContext("/error", ex -> respond(ex, 503, "text/plain", "down"));
        server.createContext("/missing", ex -> respond(ex, 404, "text/plain", "nope"));
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void respond(HttpExchange ex, int status, String type, String body) throws IOException {
        hits.incrementAndGet();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (type != null) {
            ex.getResponseHeaders().add("Content-Type", type);
        }
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void redirect(HttpExchange ex, String location) throws IOException {
        hits.incrementAndGet();
        ex.getResponseHeaders().add("Location", location);
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    private SafeFetcher fetcher(TestProperties properties) {
        DynamicIngestProperties built = properties.build();
        UrlGuard guard = new UrlGuard(
                built,
                host -> switch (host) {
                    case "site.test", "other.test" -> new InetAddress[] {InetAddress.getLoopbackAddress()};
                    case "metadata.test" -> new InetAddress[] {InetAddress.getByName("169.254.169.254")};
                    default -> throw new java.net.UnknownHostException(host);
                },
                address -> !address.isLoopbackAddress() && UrlGuard.isBlocked(address));
        return new SafeFetcher(built, guard);
    }

    private TestProperties local() {
        return TestProperties.defaults()
                .httpsOnly(false)
                .domains("site.test", "metadata.test")
                .readTimeout(Duration.ofSeconds(1));
    }

    private URI url(String path) {
        return URI.create("http://site.test:" + port + path);
    }

    @Test
    void fetchesAnAllowedPage() {
        try (SafeFetcher fetcher = fetcher(local())) {
            SafeFetcher.Fetched page = fetcher.fetch(url("/page"));
            assertThat(page.mediaType()).isEqualTo("text/html");
            assertThat(page.text()).isEqualTo("<p>hello</p>");
            assertThat(page.fetchedAt()).isNotNull();
        }
    }

    @Test
    void refusesAContentTypeOffTheList() {
        try (SafeFetcher fetcher = fetcher(local())) {
            assertThatThrownBy(() -> fetcher.fetch(url("/binary")))
                    .isInstanceOf(BlockedUrlException.class)
                    .hasMessageContaining("application/octet-stream");
            assertThatThrownBy(() -> fetcher.fetch(url("/no-type"))).isInstanceOf(BlockedUrlException.class);
        }
    }

    @Test
    void refusesABodyOverTheSizeLimitWithOrWithoutContentLength() {
        try (SafeFetcher fetcher = fetcher(local().maxBytes(1000))) {
            assertThatThrownBy(() -> fetcher.fetch(url("/big")))
                    .isInstanceOf(BlockedUrlException.class)
                    .hasMessageContaining("1000");
            assertThatThrownBy(() -> fetcher.fetch(url("/big-chunked")))
                    .isInstanceOf(BlockedUrlException.class)
                    .hasMessageContaining("more than the limit");
        }
    }

    @Test
    void timesOutOnASlowServer() {
        try (SafeFetcher fetcher = fetcher(local().readTimeout(Duration.ofMillis(300)))) {
            assertThatThrownBy(() -> fetcher.fetch(url("/slow")))
                    .isInstanceOf(FetchException.class)
                    .satisfies(e -> assertThat(((FetchException) e).retryable()).isTrue());
        }
    }

    @Test
    void refusesARedirectToTheMetadataAddress() {
        try (SafeFetcher fetcher = fetcher(local())) {
            assertThatThrownBy(() -> fetcher.fetch(url("/to-metadata"))).isInstanceOf(BlockedUrlException.class);
        }
    }

    @Test
    void refusesARedirectToAnAllowedHostThatResolvesToTheMetadataAddress() {
        try (SafeFetcher fetcher = fetcher(local())) {
            assertThatThrownBy(() -> fetcher.fetch(url("/to-metadata-host")))
                    .isInstanceOf(BlockedUrlException.class)
                    .hasMessageContaining("169.254.169.254");
        }
    }

    @Test
    void refusesARedirectToAHostOffTheAllowlist() {
        try (SafeFetcher fetcher = fetcher(local())) {
            assertThatThrownBy(() -> fetcher.fetch(url("/to-other")))
                    .isInstanceOf(BlockedUrlException.class)
                    .hasMessageContaining("other.test");
        }
    }

    @Test
    void refusesAPlainHttpUrlWhenHttpsOnlyIsOn() {
        try (SafeFetcher fetcher = fetcher(local().httpsOnly(true))) {
            assertThatThrownBy(() -> fetcher.fetch(url("/page"))).isInstanceOf(BlockedUrlException.class);
            assertThat(hits).hasValue(0);
        }
    }

    @Test
    void refusesALoopbackAddressWhenNotExplicitlyLetThrough() {
        DynamicIngestProperties built = local().build();
        UrlGuard strict = new UrlGuard(built, host -> new InetAddress[] {InetAddress.getLoopbackAddress()});
        try (SafeFetcher fetcher = new SafeFetcher(built, strict)) {
            assertThatThrownBy(() -> fetcher.fetch(url("/page"))).isInstanceOf(BlockedUrlException.class);
            assertThat(hits).hasValue(0);
        }
    }

    @Test
    void stopsAfterTooManyRedirects() {
        try (SafeFetcher fetcher = fetcher(local().maxRedirects(2))) {
            assertThatThrownBy(() -> fetcher.fetch(url("/loop")))
                    .isInstanceOf(BlockedUrlException.class)
                    .hasMessageContaining("redirects");
            assertThat(hits).hasValue(3);
        }
    }

    @Test
    void marksServerErrorsRetryableAndClientErrorsNot() {
        try (SafeFetcher fetcher = fetcher(local())) {
            assertThatThrownBy(() -> fetcher.fetch(url("/error")))
                    .isInstanceOf(FetchException.class)
                    .satisfies(e -> assertThat(((FetchException) e).retryable()).isTrue());
            assertThatThrownBy(() -> fetcher.fetch(url("/missing")))
                    .isInstanceOf(FetchException.class)
                    .satisfies(e -> assertThat(((FetchException) e).retryable()).isFalse());
        }
    }
}
