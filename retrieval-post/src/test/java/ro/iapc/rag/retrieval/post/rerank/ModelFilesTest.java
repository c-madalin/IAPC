package ro.iapc.rag.retrieval.post.rerank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ro.iapc.rag.retrieval.post.rerank.PinnedModel.ModelFile;

class ModelFilesTest {

    private static final byte[] CONTENT = "pretend model".getBytes(StandardCharsets.UTF_8);
    private static final ModelFile FILE = new ModelFile("onnx/model.onnx", "model.onnx", sha256(CONTENT));

    @TempDir
    Path dir;

    private final AtomicInteger downloads = new AtomicInteger();

    private ModelFiles.Downloader serving(byte[] body) {
        return (url, target) -> {
            downloads.incrementAndGet();
            assertThat(url).contains(PinnedModel.REVISION);
            Files.write(target, body);
        };
    }

    @Test
    void downloadsAMissingFileAndChecksIt() throws Exception {
        ModelFiles.ensure(dir, List.of(FILE), true, serving(CONTENT));

        assertThat(dir.resolve("model.onnx")).hasBinaryContent(CONTENT);
        assertThat(downloads).hasValue(1);
    }

    @Test
    void keepsAFileThatMatchesWithoutDownloading() throws Exception {
        Files.write(dir.resolve("model.onnx"), CONTENT);

        ModelFiles.ensure(dir, List.of(FILE), true, serving(CONTENT));

        assertThat(downloads).hasValue(0);
    }

    @Test
    void replacesAFileWithTheWrongChecksum() throws Exception {
        Files.writeString(dir.resolve("model.onnx"), "tampered");

        ModelFiles.ensure(dir, List.of(FILE), true, serving(CONTENT));

        assertThat(dir.resolve("model.onnx")).hasBinaryContent(CONTENT);
    }

    @Test
    void refusesADownloadWithTheWrongChecksumAndLeavesNoFile() {
        assertThatThrownBy(() -> ModelFiles.ensure(dir, List.of(FILE), true, serving("other".getBytes())))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Checksum mismatch");
        assertThat(dir).isEmptyDirectory();
    }

    @Test
    void refusesAMissingFileWhenDownloadIsOff() {
        assertThatThrownBy(() -> ModelFiles.ensure(dir, List.of(FILE), false, serving(CONTENT)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("download is off");
        assertThat(downloads).hasValue(0);
    }

    @Test
    void theUrlsPointAtThePinnedRevision() {
        assertThat(PinnedModel.FILES)
                .extracting(ModelFile::url)
                .allSatisfy(url -> assertThat(url)
                        .startsWith("https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/"
                                + "233902d25c440f23af6f7d6e94d2946bac0bee0a/"));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
