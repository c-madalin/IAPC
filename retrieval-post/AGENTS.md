# retrieval-post (Story 4: post-retrieval and grounding)

Owner: `<story-4-owner>`. Port 8085. Package `ro.iapc.rag.retrieval.post`.

Takes the question and retrieval-pre's candidates, picks and expands the best ones, and produces a grounded,
cited answer or "I don't know".

## Code

- `AnswerService`: reranks the candidates (Task 4.1), takes the first `max-context-chunks`, builds
  `CONTEXT [source, version, page]` blocks and calls the chat model. A failed, slow or unloaded reranker keeps the
  vector order.
- `rerank/`: `Reranker` (the interface tests fake), `CrossEncoderReranker` (ONNX Runtime plus DJL's Hugging Face
  tokenizer), `PinnedModel` (model id, revision and SHA-256 of each file), `ModelFiles` (download and checksum),
  `RerankProperties` (`rag.rerank.*`). The real reranker bean is `@Lazy`; a `@Primary` fake in a test means it is
  never created, so tests never download the model. Refuses without a model call when there are no chunks. Emits
  `rag.refusals` and `rag.llm.tokens`.
- `ChatModelConfiguration`: Ollama chat model from `rag.answer.*`.
- Neighbors: call retrieval-pre with `ServiceClients.forService(ServiceNames.RETRIEVAL_PRE)` and
  `GET /chunks/neighbors`.

## Tasks (full criteria in docs/epic-1-tasks.md)

- [x] 4.1 Cross-encoder reranker: wide top-N (20) to top-k (5); measured MRR or recall improvement on the golden set
  (`--eval.rerank=false` vs `true`); pinned model version and documented latency; on failure keep the original order.
- [ ] 4.2 Merge adjacent chunks by `chunk_index`, dedupe overlap, token budget, never cross documents; tests for the
  first chunk, last chunk and a single-chunk document.
- [ ] 4.3 Header on every block; prompt says answer only from context and cite; below the similarity threshold answer
  "I don't know"; threshold justified with eval data (`topSimilarity` is in every eval result); all 10 out-of-scope
  questions refused.

The reranker writes its score into `Chunk.score` with `withScore`. The threshold compares `Chunk.similarity`, which
no stage overwrites.

The eval harness (Task 4.4) lives in the `eval` module; see its AGENTS.md.

The cross-encoder is `cross-encoder/ms-marco-MiniLM-L6-v2` at revision `233902d`, run in this JVM (decisions,
2026-12-07). `CrossEncoderRerankerTest` runs the real model when `RERANK_TEST_MODEL_DIR` points at a folder with
the two files; CI skips it.

## Tests

`AnswerControllerTest` with `FakeChatModel` shows the pattern. Assert on `chatModel.lastPrompt()` to check what the
model was given.
