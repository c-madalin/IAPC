package ro.iapc.rag.retrieval.post.rerank;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ro.iapc.rag.retrieval.post.rerank.PinnedModel.ModelFile;

/** Makes sure the pinned model files are in a folder, with the right checksums. */
final class ModelFiles {

    private static final Logger log = LoggerFactory.getLogger(ModelFiles.class);

    interface Downloader {
        void download(String url, Path target) throws IOException, InterruptedException;
    }

    private ModelFiles() {}

    /**
     * Returns once every file is in {@code dir} with its pinned SHA-256. A missing or different file is downloaded
     * when {@code download} is on; otherwise, or when the download doesn't match either, it throws.
     */
    static void ensure(Path dir, List<ModelFile> files, boolean download, Downloader downloader)
            throws IOException, InterruptedException {
        Files.createDirectories(dir);
        for (ModelFile file : files) {
            Path target = dir.resolve(file.localName());
            if (Files.exists(target) && sha256(target).equals(file.sha256())) {
                continue;
            }
            if (!download) {
                throw new IOException(target + " is missing or doesn't match the pinned checksum, and download is off");
            }
            Path partial = Files.createTempFile(dir, file.localName(), ".part");
            try {
                log.info("Downloading {} to {}", file.url(), target);
                downloader.download(file.url(), partial);
                String actual = sha256(partial);
                if (!actual.equals(file.sha256())) {
                    throw new IOException(
                            "Checksum mismatch for " + file.url() + ": expected " + file.sha256() + ", got " + actual);
                }
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(partial);
            }
        }
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Plain JDK client. Hugging Face answers with a redirect to its CDN. */
    static Downloader http() {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        return (url, target) -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(10))
                    .GET()
                    .build();
            HttpResponse<Path> response = client.send(
                    request,
                    HttpResponse.BodyHandlers.ofFile(
                            target, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
            if (response.statusCode() != 200) {
                throw new IOException("GET " + url + " answered " + response.statusCode());
            }
        };
    }
}
