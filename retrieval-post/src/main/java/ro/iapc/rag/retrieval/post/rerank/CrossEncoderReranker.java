package ro.iapc.rag.retrieval.post.rerank;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.djl.util.PairList;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.io.IOException;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the pinned cross-encoder ({@link PinnedModel}) with ONNX Runtime in this JVM. The tokenizer is Hugging Face's
 * Rust tokenizer through DJL. Both jars carry native libraries for linux-x64, linux-aarch64 and osx-aarch64, so the
 * same code runs in Docker on an x86 machine and on Apple silicon.
 *
 * <p>Loading happens in the background, so a first-time download doesn't hold up startup. Until it's done, or if it
 * failed, {@link #score} throws and the caller keeps the vector order.
 */
public final class CrossEncoderReranker implements Reranker, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CrossEncoderReranker.class);

    private record Loaded(OrtEnvironment env, OrtSession session, HuggingFaceTokenizer tokenizer, boolean typeIds) {}

    private final CompletableFuture<Loaded> model;

    private CrossEncoderReranker(CompletableFuture<Loaded> model) {
        this.model = model;
    }

    /** Starts fetching (if needed) and loading the model on a background thread and returns at once. */
    public static CrossEncoderReranker loadInBackground(RerankProperties properties) {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        CompletableFuture<Loaded> future = CompletableFuture.supplyAsync(
                () -> {
                    try {
                        ModelFiles.ensure(
                                properties.modelDir(), PinnedModel.FILES, properties.download(), ModelFiles.http());
                        return load(properties.modelDir(), properties.maxLength(), properties.threads());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while loading the reranker", e);
                    } catch (IOException | OrtException e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                },
                executor);
        future.whenComplete((loaded, error) -> {
            executor.shutdown();
            if (error != null) {
                log.error(
                        "Reranker {} not loaded, answers keep the vector order: {}",
                        PinnedModel.ID,
                        error.getMessage(),
                        error);
            }
        });
        return new CrossEncoderReranker(future);
    }

    /** Loads the model from a folder that already holds the checked files. */
    public static CrossEncoderReranker loadNow(Path dir, int maxLength, int threads) throws IOException, OrtException {
        return new CrossEncoderReranker(CompletableFuture.completedFuture(load(dir, maxLength, threads)));
    }

    private static Loaded load(Path dir, int maxLength, int threads) throws IOException, OrtException {
        long start = System.nanoTime();
        // DJL otherwise probes the EC2 metadata address to send usage data, which also stalls startup off EC2.
        System.setProperty("OPT_OUT_TRACKING", "true");
        HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.builder()
                .optTokenizerPath(dir.resolve(PinnedModel.TOKENIZER.localName()))
                .optMaxLength(maxLength)
                .optTruncation(true)
                .optPadding(true)
                .build();
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        // ONNX Runtime sends usage telemetry unless told not to.
        env.setTelemetry(false);
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(threads);
        OrtSession session =
                env.createSession(dir.resolve(PinnedModel.MODEL.localName()).toString(), options);
        boolean typeIds = session.getInputNames().contains("token_type_ids");
        log.info(
                "Reranker {}@{} loaded in {} ms, {} threads, inputs {}",
                PinnedModel.ID,
                PinnedModel.REVISION.substring(0, 7),
                (System.nanoTime() - start) / 1_000_000,
                threads,
                session.getInputNames());
        return new Loaded(env, session, tokenizer, typeIds);
    }

    public boolean isReady() {
        return model.isDone() && !model.isCompletedExceptionally();
    }

    @Override
    public double[] score(String query, List<String> texts) {
        if (texts.isEmpty()) {
            return new double[0];
        }
        Loaded m = loaded();
        PairList<String, String> pairs = new PairList<>(texts.size());
        for (String text : texts) {
            pairs.add(query, text == null ? "" : text);
        }
        // Padding is to the longest pair in the batch, so all rows have the same length.
        Encoding[] encodings = m.tokenizer().batchEncode(pairs);
        int rows = encodings.length;
        int cols = encodings[0].getIds().length;
        long[] shape = {rows, cols};
        Map<String, OnnxTensor> inputs = new HashMap<>();
        try {
            inputs.put("input_ids", tensor(m.env(), encodings, Encoding::getIds, shape));
            inputs.put("attention_mask", tensor(m.env(), encodings, Encoding::getAttentionMask, shape));
            if (m.typeIds()) {
                inputs.put("token_type_ids", tensor(m.env(), encodings, Encoding::getTypeIds, shape));
            }
            try (OrtSession.Result result = m.session().run(inputs)) {
                float[][] logits = (float[][]) result.get(0).getValue();
                double[] scores = new double[rows];
                for (int i = 0; i < rows; i++) {
                    scores[i] = 1.0 / (1.0 + Math.exp(-logits[i][0]));
                }
                return scores;
            }
        } catch (OrtException e) {
            throw new IllegalStateException("Reranker inference failed: " + e.getMessage(), e);
        } finally {
            inputs.values().forEach(OnnxTensor::close);
        }
    }

    private Loaded loaded() {
        Loaded m = model.getNow(null);
        if (m != null) {
            return m;
        }
        if (model.isCompletedExceptionally()) {
            throw new IllegalStateException("Reranker failed to load, see the startup log");
        }
        throw new IllegalStateException("Reranker is still loading");
    }

    private interface Column {
        long[] of(Encoding encoding);
    }

    private static OnnxTensor tensor(OrtEnvironment env, Encoding[] encodings, Column column, long[] shape)
            throws OrtException {
        LongBuffer buffer = LongBuffer.allocate(Math.toIntExact(shape[0] * shape[1]));
        for (Encoding encoding : encodings) {
            buffer.put(column.of(encoding));
        }
        buffer.flip();
        return OnnxTensor.createTensor(env, buffer, shape);
    }

    @Override
    public void close() {
        Loaded m = model.getNow(null);
        if (m != null) {
            try {
                m.session().close();
            } catch (OrtException e) {
                log.warn("Closing the reranker session failed", e);
            }
            m.tokenizer().close();
        }
    }
}
