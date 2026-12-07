package ro.iapc.rag.retrieval.post.rerank;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param enabled whether to rerank when the request's {@code stages.rerank} is null
 * @param modelDir folder with the pinned model files; missing or wrong files are downloaded there when
 *     {@code download} is on
 * @param download fetch missing model files from Hugging Face at the pinned revision on startup
 * @param timeout longest a rerank call may take before the original order is kept
 * @param maxLength tokens per query and chunk pair; longer chunks are truncated
 * @param threads ONNX Runtime intra-op threads; 0 means up to 4, depending on the CPUs
 */
@ConfigurationProperties("rag.rerank")
public record RerankProperties(
        Boolean enabled, Path modelDir, Boolean download, Duration timeout, int maxLength, int threads) {

    public RerankProperties {
        if (enabled == null) {
            enabled = true;
        }
        if (modelDir == null) {
            modelDir = Path.of("models", PinnedModel.FOLDER);
        }
        if (download == null) {
            download = true;
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            timeout = Duration.ofSeconds(5);
        }
        if (maxLength <= 0) {
            maxLength = 512;
        }
        if (threads <= 0) {
            threads = Math.min(4, Runtime.getRuntime().availableProcessors());
        }
    }
}
