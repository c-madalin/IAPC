package ro.iapc.rag.retrieval.post.rerank;

import java.util.List;

/**
 * The cross-encoder this service runs, pinned to one Hugging Face revision. The SHA-256 of every file is checked
 * before it is loaded, so a changed upload or a broken download never reaches ONNX Runtime. Changing the model means
 * new values here and a new eval run.
 */
public final class PinnedModel {

    public static final String ID = "cross-encoder/ms-marco-MiniLM-L6-v2";
    public static final String REVISION = "233902d25c440f23af6f7d6e94d2946bac0bee0a";
    public static final String FOLDER = "ms-marco-MiniLM-L6-v2-" + REVISION.substring(0, 7);

    /** A file of the model: where it is in the repository and its SHA-256. */
    public record ModelFile(String repoPath, String localName, String sha256) {

        public String url() {
            return "https://huggingface.co/" + ID + "/resolve/" + REVISION + "/" + repoPath;
        }
    }

    public static final ModelFile MODEL = new ModelFile(
            "onnx/model.onnx", "model.onnx", "5d3e70fd0c9ff14b9b5169a51e957b7a9c74897afd0a35ce4bd318150c1d4d4a");

    public static final ModelFile TOKENIZER = new ModelFile(
            "tokenizer.json", "tokenizer.json", "d241a60d5e8f04cc1b2b3e9ef7a4921b27bf526d9f6050ab90f9267a1f9e5c66");

    public static final List<ModelFile> FILES = List.of(MODEL, TOKENIZER);

    private PinnedModel() {}
}
