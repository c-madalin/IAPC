# Open items and placeholders

Everything still undecided or stubbed, in one place. When you resolve one, delete it here and note the decision in
`docs/decisions.md` if it's a decision.

## To decide or provide

| Item | Where it shows up | Owner |
|---|---|---|
| Story owners and their GitHub handles | `.github/CODEOWNERS` is fully commented out with `<story-N-owner>` and `<infra-owner-N>` placeholders | team |
| Who takes two stories | README module table says "Story N" only | team |
| Branch protection | Not enabled yet. Settings in `docs/branch-protection.md`; needs the repo admin (c-madalin) | repo admin |
| Numeric targets to agree with the product owner | Watcher latency (30 s proposed), ReDoS time limit (100 ms per adversarial query of 2000 characters used in `QueryNormalizerTest`; 2000 characters is also the query cap), multi-query latency and token caps, similarity threshold, eval tolerance (0.02) | each story owner |
| Second embedding model for the re-index demo | `mxbai-embed-large` (1024 dims) is listed in `rag.store.models` as a candidate | Story 1 |
| Golden set size | 19 questions in `eval/data/golden-set.json` (14 starter, 5 from Story 3); Story 4 Task 4 needs at least 30 including unanswerable ones | Story 4 |
| OR across different filter fields | The parser (Story 3 Task 1) has OR only within one key and AND between keys, as agreed on 2026-11-22. Ask the product owner whether "AND/OR" also needs `source=a OR page>5` | Story 3 |
| Eval report for Story 3 | The golden set and retrieval-pre changed, so `eval/reports/latest.json` is stale and CI's eval-check fails until someone runs `make eval` with Ollama (the MacBook) and commits the report. Compare recall@k and MRR with `eval/baseline.json` | Story 3 |
| Postman collection run | `docs/postman/iapc-filters.postman_collection.json` and `iapc-all.postman_collection.json` have not been run against a stack with ingested PDFs yet. Only the JavaScript of the second one was syntax-checked. Run both on a machine with Ollama | Stories 1 to 4 |
| Reranker measurements | Story 4 Task 1 needs the golden-set gain and the latency on the presentation machine. Run `make eval ARGS="--eval.rerank=false --eval.out=eval/reports/no-rerank.json"` and `make eval` on the MacBook, compare `context_mrr` and `context_recall_at_k`, and note the `rerank` stage time | Story 4 |
| Fewer than topN results with filters | pgvector's HNSW index filters after the index scan, so once old versions pile up, a default `is_latest` search can return fewer than `topN` chunks. Check `hnsw.ef_search` or iterative scans when it shows up. `DynamicIngestionIT` saw an empty result with fake embeddings when the query shared no word with the document | Stories 2 and 3 |
| Story 2 numeric targets | Values used: watcher scan every 10 s (target 30 s), 5 tries per job with 2 s backoff doubling to at most 5 minutes, 10 MiB body limit, 5 s connect and 20 s read timeouts, 3 redirects, 20 files per repository folder, 1 h webhook dedupe window. All are settings | Story 2 owner and product owner |
| Default domain allowlist | `en.wikipedia.org`, `www.cisa.gov`, `api.github.com`, `raw.githubusercontent.com`, chosen for the demo sources | Story 2 owner and product owner |
| Story 2 golden-set questions | The decision asks each owner for about 5 questions. Questions on web content need a pinned dynamic corpus that the eval can ingest without the internet, for example files in the drop folder | Story 2 and Story 4 |

## Stubs in the walking skeleton

`grep -rn "TODO(story-" --include=*.java .` lists them in code.

| Story / task | Stub today |
|---|---|
| 1.1 | The manual check of 20 random chunks is still to be done (`docs/story-1-chunk-check.md`) |
| 3.4 | Not started; `stages.expand` is ignored |
| 4.2 | No stitching; the neighbors endpoint exists in retrieval-pre |
| 4.3 | Citation headers and a grounded prompt exist; no similarity threshold |
| 4.4 | Runner computes recall@k, MRR, refusal accuracy and a citation-in-context faithfulness check; an LLM-judge faithfulness check is still TODO |

## Known limitations of the setup

- On Linux with ufw or firewalld, containers can't reach host Ollama or a `make dev` service until the firewall
  allows it (see docs/development.md).
- `make dev` assumes `.env` exists and that the service's container can be stopped.
- The gateway exposes every registered service under `/<service-id>/**`. Fine for coursework; production needs
  explicit routes.
- ingest-dynamic keeps its job queue and webhook event ids in memory. A restart loses queued retries and forgets
  which events it has seen. The drop folder recovers on the next scan; a lost webhook needs the vendor to resend.
- Re-indexing (Story 1 Task 4) refuses to run once a dynamic document has more than one version.
  `ReindexService` copies only `is_latest` chunks, but `ManifestRepository.copyForIndex` copies every manifest row,
  so the new table shows drift and isn't activated. Re-index needs to copy old versions too, or copy only the
  latest manifest rows. Story 1 owner
- Chunks of web pages and Markdown have no `page`, and retrieval-post's citation header prints `page: null` for
  them (Story 4 Task 3).
- The full `/api/ask` flow with filters and reranking has not run end to end on a stack with real models yet. Each
  stage was checked on its own: filters and query preparation through the gateway, the reranker model download and
  load in Docker.
- When Eureka has no instance of a stage, `ServiceClients` throws `IllegalStateException` ("No instances available"),
  which `AskService` doesn't catch, so `/api/ask` answers 500 instead of 502. Found while testing Story 3 Task 1.
