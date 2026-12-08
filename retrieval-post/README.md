# retrieval-post: Story 4, post-retrieval and grounding

retrieval-post (port 8085) takes the question and retrieval-pre's 20 candidates, reranks them, keeps the best 5
and asks the chat model for an answer that cites its sources.

Task 4.1, the reranker, is implemented. Tasks 4.2 (neighbor stitching) and 4.3 (citations and the "I don't know"
threshold) are still open. The evaluation harness for Task 4.4 lives in the `eval` module.

## Task 4.1: cross-encoder reranker

The reranker scores each (question, chunk) pair with the cross-encoder `cross-encoder/ms-marco-MiniLM-L6-v2`. It
runs in this JVM, on ONNX Runtime with DJL's Hugging Face tokenizer, so no extra container is needed. Those jars
include native libraries for Linux x64, Linux arm64 and Apple Silicon.

The flow in `AnswerService` has four steps:

1. retrieval-pre returns 20 candidates by vector similarity.
2. The reranker scores all 20 and sorts them by its score.
3. `AnswerService` keeps the first 5 (`RERANK_TOP_K`) and builds the prompt from them.
4. The reranker writes its score into `Chunk.score`. `Chunk.similarity` keeps the vector similarity, which the
   Task 4.3 threshold will use.

If the reranker throws, takes longer than 5 s, or hasn't loaded its model yet, the candidates keep the vector order
and the answer still goes out. The service logs a warning when that happens.

### The model

`PinnedModel` fixes the model to revision `233902d` and stores the SHA-256 of `onnx/model.onnx` and
`tokenizer.json`. On first start, `ModelFiles` downloads the two files (90 MB) from Hugging Face, checks both
hashes and loads the model in the background. Compose keeps the files in the `rerank-models` volume, so later
starts skip the download. Telemetry is off in both libraries.

On a Ryzen 5 5600H, 20 chunks of about 500 tokens took 1.6 s at 512 tokens per pair, and 0.56 s at 256.

### Measuring it

The eval adds `context_recall_at_k` and `context_mrr`. They are computed on the chunks the answer used, after
reranking. `recall_at_k` and `mrr` come from retrieval-pre, before reranking, so they can't show the reranker's
effect. To compare the two runs:

```
make eval ARGS="--eval.rerank=false --eval.out=eval/reports/no-rerank.json"
make eval
```

A request can also turn reranking off for itself with `stages.rerank=false`.

## Settings

| Env var | Default | Meaning |
|---|---|---|
| `RERANK_ENABLED` | `true` | Turns reranking on or off |
| `RERANK_TOP_K` | `5` | Chunks kept for the prompt |
| `RERANK_TIMEOUT` | `5s` | After this, the vector order is used |
| `RERANK_MAX_LENGTH` | `512` | Tokens per (question, chunk) pair |
| `RERANK_THREADS` | `0` | ONNX Runtime threads. 0 means up to 4, depending on the CPUs |
| `RERANK_MODEL_DIR` | `./models/ms-marco-MiniLM-L6-v2-233902d` | Where the model files live |
| `RERANK_MODEL_DOWNLOAD` | `true` | Download the files if they are missing |

## Tests

```
./mvnw -pl retrieval-post -am test
```

`RerankingTest` and `AnswerControllerTest` use a fake `Reranker`, so they never download the model.
`ModelFilesTest` checks the download and the hash check. `CrossEncoderRerankerTest` runs the real model only when
`RERANK_TEST_MODEL_DIR` points at a folder with the two files. CI skips it.

## Still to do

- Measure the golden-set gain and the latency on the presentation MacBook (`docs/open-items.md`).
- Run `/api/ask` end to end with filters and reranking on a stack with real models.
