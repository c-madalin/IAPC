# Decisions

Agreed on 2026-11-22 when the base setup was planned. Add a dated entry when a decision changes; don't rewrite
history.

| Topic | Decision | Why |
|---|---|---|
| Stack | Spring Boot 4.0.10, Spring Cloud 2025.1.5, Spring AI 2.0.3, Java 21, Maven wrapper | The professor's lines (Boot 4.0, Cloud 2025.1, AI 2.0) with the latest patches. Spring AI 2.0.3 and Cloud 2025.1.5 are both built against Boot 4.0.10. Bump all three together |
| Models | Ollama: `qwen2.5:7b` for chat, `nomic-embed-text` (768 dims) for embeddings | No API costs or keys. 7B follows grounding and citation instructions much better than 1.5B and fits 8 GB of VRAM or an M-series Mac |
| Ollama location | On the host by default; optional `ollama-gpu` compose profile for NVIDIA | Docker on macOS can't use the Apple GPU |
| Vector DB | pgvector | Matches the professor's design. Qdrant from the class demo is gone |
| Old demo code | Removed (still in git history). The six PDFs moved to `resources/` | Fresh multi-module layout |
| Team split | 3 people, all four stories built, one person takes two; infra owned by the two infra owners | |
| Request flow | Separate `rag-api` orchestrator calls retrieval-pre, then retrieval-post | Each story is a stage that can be tested alone; the eval hits one endpoint |
| Schema | Flyway, run only by ingest-static. Migration files live in rag-store so tests in other modules can apply them | Versioned, reviewable schema; no race between services |
| Re-index | One vector table per embedding model plus `index_registry` with the active one | Story 1 Task 4 needs a re-index with a different model. Switching is one transaction, so there's no downtime |
| Neighbors | retrieval-pre serves `GET /chunks/neighbors`; retrieval-post calls it | Only ingestion and retrieval-pre touch the vector tables |
| Shared code | `rag-common` (contracts), `rag-platform` (Spring setup), `rag-store` (pgvector), `rag-test-support` (fakes) | One definition of contracts and metadata keys |
| Eval | Separate `eval` module, owned by the Story 4 person | Keeps test-harness code out of the runtime images |
| Eval gate | The eval runs locally; CI checks the committed report's pipeline hash and fails on a drop of more than 0.02 in recall@k, MRR, refusal accuracy or citation faithfulness | Real models can't run in CI at useful quality |
| Base scope | Walking skeleton: every endpoint exists with a trivial implementation, so `/api/ask` works end to end on day one | Owners replace stubs instead of designing wiring |
| ingest-dynamic stub | Returns 501 | No URL fetching before the SSRF guard exists |
| Dev loop | `make dev svc=X` runs X on the host and the rest in Docker; `make up` for the full stack | Fast feedback and direct logs, which also suits coding agents |
| Formatting | Spotless with palantir-java-format | |
| Tests | JUnit 5, AssertJ, Mockito; Testcontainers pgvector and fake models; no Ollama in CI | Fast and deterministic |
| Git flow | Feature branch, PR, 1 approval, green CI, squash merge | Professor's baseline requires peer review |
| CI extras | JaCoCo summary without a threshold, gitleaks, PR template, CODEOWNERS, Dependabot | |
| Task runner | Makefile | Preinstalled on Linux and macOS |
| Observability | `grafana/otel-lgtm` behind compose profile `obs`; services export OTLP; two dashboards (service health, RAG pipeline) | Promtail is end of life; one container instead of five |
| Logging | Plain console lines with trace and span ids; the same events go to Loki over OTLP | Readable for people and agents; meets "errors and key events are logged" |
| Secrets | `.env` requires `POSTGRES_PASSWORD` and `VENDOR_WEBHOOK_SECRET`. The professor's `LLM_API_KEY` is dropped | Ollama needs no key |
| Package | groupId `ro.iapc`, packages `ro.iapc.rag.<module>` | |
| Agent tooling | `AGENTS.md` (source), `CLAUDE.md` imports it; skills in `.claude/skills/` | The team uses Claude Code and OpenCode |
| Ports | Fixed: rag-api 8081, ingest-static 8082, ingest-dynamic 8083, retrieval-pre 8084, retrieval-post 8085 | Predictable in host mode and logs |
| Lombok | Not used; records and constructors instead | One less annotation processor on Boot 4 |
| Service calls | `ServiceClients` adds the load-balancer interceptor to a private builder | A `@LoadBalanced RestClient.Builder` bean is picked up by Eureka's own HTTP client, which then can't register |

## Deviations from the professor's notes

- `LLM_API_KEY` is not required (Ollama).
- Flyway creates the schema instead of Spring AI's `initialize-schema`.
- One vector table per embedding model instead of a single `vector_store`, and no `EMBEDDING_DIMENSIONS` variable.
- A seventh service, `rag-api`, owns the public `/api/ask`.
- Versions are the latest patches of the lines he chose.

## Later entries

- 2026-11-22. All prose in the repo goes through the `unslop` skill, and every change updates the matching page in
  `docs/` in the same commit. Both rules are in `AGENTS.md`. The repo copy of `unslop` drops
  `disable-model-invocation` so agents can load it themselves.

- 2026-12-05. The table and multi-column fixture PDFs moved from `resources/` to
  `ingest-static/src/test/resources/sample-set/`. The running stack and the eval ingest `resources/`, and the
  multi-column fixture's password and MFA rules ranked above the handbook on q01 and q02, which dropped MRR from
  0.909 to 0.803. `StaticIngestionIT` still ingests a sample set with a table PDF and a multi-column PDF end to end,
  which is Story 1 Task 1's criterion. The Story 1 owner agreed.

- 2026-12-05. `eval/baseline.json` moved to a full run with `qwen2.5:7b` on the six handbook PDFs: recall@5 1.0, MRR
  0.864, refusal accuracy 1.0, citation faithfulness 1.0. The old baseline was retrieval only and predates Story 1's
  overlapping chunks. MRR is 0.045 lower because of q07 alone: the expected `policy_incidentmanagement.pdf` chunk
  now ranks second behind an `authentication_datahandling.pdf` chunk that also forbids personal email (similarity
  0.545 against 0.543). Refusal accuracy and citation faithfulness are now gated too.

### 2026-11-22: shared groundwork for parallel story work

Agreed by the whole team before the stories split up. The groundwork lands in one PR, so every story builds on the
same shared code.

| Topic | Decision | Why |
|---|---|---|
| Chunk scores | `Chunk` gets a `similarity` field that always holds the cosine similarity from the vector search. `score` holds the ranking score of the latest stage (RRF after multi-query, reranker score after reranking). When fusion sees the same chunk more than once, it keeps the highest similarity. The "I don't know" threshold (4.3) reads `similarity` | Fusion and reranking would otherwise overwrite the value the threshold compares against |
| Filter syntax (3.1) | Bracket operators in the URL: `?source=a.pdf&source=b.pdf&page[gte]=3`. Repeated values of one field are OR, different fields are AND. Operators: `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in` | Every key maps to one `FilterExpressionBuilder` call; no parser or escaping rules. OR across different fields isn't possible yet (see open items) |
| Latest version by default (2.2, 3.1) | retrieval-pre adds `is_latest == true` to every search, unless the request filters on `version` | One rule for every caller. It also hides chunks that are still being written (see "Chunk writes") |
| Watcher folder (2.3) | ingest-dynamic watches its own drop folder, not `./resources` | Story 2 doesn't wait for Story 1's update and delete work, and no file goes through both ingestion paths |
| Chunker | New `rag-ingest` module with PDF reading, splitting and metadata. Only the two ingestion services depend on it. Story 1 owns it | Remote PDFs (2.1) need the same chunking as local ones, and retrieval services shouldn't carry PDF libraries |
| Manifest | `ManifestRepository` and `ManifestEntry` move to rag-store, next to the migration that creates the table. A `source_type` column (`static` or `dynamic`) is added. Story 1 still owns the schema | Both ingestion services write to the manifest, so reconciliation (1.4) covers dynamic rows too |
| Chunk writes (1.2, 2.2) | Stage, then flip. New chunks are written hidden (`is_latest=false`, version kept under `staged_version`). One short transaction then retires the old chunks (deleted for static documents, flagged `is_latest=false` for dynamic ones) and publishes the new ones. `ChunkWriter` in rag-store does this | The embedding calls happen outside the transaction, so it stays short. Queries never see a mix or an empty result, and a failure leaves the previous version in place |
| Chat model in retrieval-pre (3.4) | retrieval-pre gets its own chat model configuration and model setting, copied from retrieval-post | Story 3 can use a smaller, faster model for query variants, and there's no shared change for 20 lines |
| Re-index (1.4) | Re-embed the stored chunk text from the active table into the new model's table | Old web versions can't be fetched again, and this needs neither `./resources` nor the network |
| Dynamic doc ids (2.1) | `web:<normalized URL>` for pages and remote files, `repo:<owner>/<repo>/<path>` for repository docs. Normalized means lowercase scheme and host, no fragment or default port, no trailing slash, sorted query parameters. Endpoints take the id as a query parameter | Readable in the golden set, logs and Postman |
| Golden set (4.4) | The Story 4 owner owns the file and writes the 10 out-of-scope questions. Every other owner appends about 5 questions that exercise their stage | Each stage's with/without measurement needs questions that touch that stage |

### 2026-12-05: Story 2 implementation choices

Proposals from the Story 2 owner, open to review in the PR.

| Topic | Decision | Why |
|---|---|---|
| HTTP client for fetching | Apache HttpClient 5 (Boot manages 5.5.2), private to `SafeFetcher` | Its `DnsResolver` hook lets the SSRF guard resolve once and choose the addresses the connection uses. The JDK client can't, and a shared `RestClient.Builder` would pick up Eureka load balancing |
| SSRF checks | Allowlist of exact host names, then every resolved address checked by its bytes, then the same addresses used to connect; redirects followed by hand and checked per hop | Host-string checks miss `2130706433` and `::ffff:127.0.0.1`, and a second DNS lookup could return a different address |
| Version checksum | SHA-256 of the cleaned text for pages and Markdown, title included, of the bytes for PDFs | A page whose HTML changes only in a timestamp or token keeps its version. A changed title is a new version, because the title is indexed with the text |
| Drop folder doc ids (2.3) | `drop:<file name>`. Deleting the file deletes every version | The file name is all the watcher knows, and a removed file shouldn't answer questions |
| Watcher | Polls size and modification time every 10 s instead of `WatchService` | File events from a bind-mounted folder don't reliably reach the container on macOS and Windows |
| Job queue | In memory: duplicates of a waiting job are dropped (ingest and delete jobs of one file have different keys, so neither drops the other), failures retried with doubling backoff, refusals not retried; `GET /jobs` shows state | Enough for one instance and the demo. Restart loses retries (open-items.md) |
| Webhook | HMAC-SHA256 of the raw body in `X-Signature: sha256=<hex>`, constant-time comparison, event id from the body or `X-Event-Id`, 1 h dedupe window | The same scheme as GitHub's `X-Hub-Signature-256` header |
| Version filter in retrieval-pre (2.2) | retrieval-pre accepts `version` and `doc_id` (one value each) until Story 3 Task 1 replaces it with the full parser | Story 2 Task 2's "explicit version returns older content" needs it now. It edits Story 3's file, so the Story 3 owner reviews it |
| Demo sources | Wikipedia's "Server-side request forgery" page, CISA's phishing-resistant MFA fact sheet (PDF) and the `docs/` folder of `ossf/scorecard` (Apache-2.0, 9 Markdown files) | Security topics close to the handbook, stable URLs, permissive licence |


### 2026-12-07: Story 3 implementation choices

Proposals from the Story 3 work, open to review in the PR.

| Topic | Decision | Why |
|---|---|---|
| Filter whitelist (3.1) | `doc_id` and `source` with `eq`, `ne`, `in`; `version` with `eq`, `in`; `page` (whole number) with every operator. `checksum`, `is_latest`, `chunk_index` and the dynamic-only keys are not filterable | These are the fields a person filters by. `is_latest` stays under retrieval-pre's control, and range operators on the text field `version` would compare strings |
| Several values (3.1) | Several values under one key are OR (`in`); for `ne` they mean "none of these" (`nin`). Several values of a range operator are an OR group. Different keys are AND | Follows the 2026-11-22 syntax. An OR of inequalities would match every chunk |
| Filter limits (3.1) | 10 keys, 20 values per key, 200 characters per value, parameter names matched by a bounded regex | Keeps the JSON path small and the parsing linear |
| Brackets in URLs (3.1) | rag-api sets `server.tomcat.relaxed-query-chars: "[,]"` | Tomcat answers 400 to an unencoded `page[gte]=3` without it, checked against the packaged rag-api |
| Normalization rules (3.2) | NFKC, invisible characters, whitespace, polite openings, trailing `?`/`!` and polite closings, in that order. The case is kept and trailing periods stay. A query the rules would empty is searched as sent | Acronym matching (3.3) needs the case. A period can end an abbreviation |
| ReDoS limits (3.2) | Queries over 2000 characters get a 400. The phrase rules only match at the start or in the last 40 characters, with no nested quantifiers. `QueryNormalizerTest` gives each of 13 adversarial 2000-character inputs 100 ms | Proposed numbers, to agree with the product owner (open-items.md) |
| Original query in logs (3.2) | One INFO line per search holds the original and the normalized query, with line breaks escaped | The task asks for the original in the logs. Escaping stops a query from forging log lines |
| Acronym expansion (3.3) | YAML file with an `acronyms` map, 38 entries taken from the acronyms in `resources/*.pdf`. Case-sensitive whole-word match plus a plural `s`; full forms appended in brackets, at most 5, skipped when already in the query. A bad file stops startup | Case-sensitive so "it" isn't IT. Appending keeps the acronym in the query, so chunks that only use the acronym still match. Failing at startup shows a typo at once instead of silently turning expansion off |
| Story 3 golden questions | q15 to q19 use acronyms (SSO, DPO, CI/CD and SAST, BYOD, PII and EU) and polite phrasing | The 2026-11-22 decision asks each owner for about 5 questions that exercise their stage |

### 2026-12-07: Story 4 Task 1 reranker

| Topic | Decision | Why |
|---|---|---|
| Where the cross-encoder runs | In retrieval-post, with ONNX Runtime 1.32.0 and DJL's Hugging Face tokenizer 0.41.0. Both jars carry native libraries for linux-x64, linux-aarch64 and osx-aarch64 | The project is presented on an M5 MacBook. Hugging Face's text-embeddings-inference CPU image (`cpu-1.10`) is amd64 only, so a sidecar would run emulated there |
| Model | `cross-encoder/ms-marco-MiniLM-L6-v2` (Apache-2.0), revision `233902d25c440f23af6f7d6e94d2946bac0bee0a`, `onnx/model.onnx` in full precision. The SHA-256 of both files is in `PinnedModel` and checked before loading | Small enough for CPU (90 MB, 22M parameters). Pinning the revision and the checksum means an upstream change can't alter results |
| Model delivery | Downloaded on first start into a Docker volume, loaded in the background. Until it's loaded, answers keep the vector order | Keeps 90 MB out of every image and out of git, and startup isn't blocked by the download |
| Telemetry | `OPT_OUT_TRACKING` for DJL, telemetry events off in ONNX Runtime, `ORT_DISABLE_TELEMETRY=1` in Compose and `make dev` | Both libraries report usage by default. DJL also probes the EC2 metadata address |
| Timeout and length | 5 s timeout, 512 tokens per pair, 4 threads. 20 chunks of about 500 tokens took 1.6 s on a Ryzen 5 5600H (0.56 s at 256 tokens) | 2 s was too close to the measured time. The M5 number is still to measure (open-items.md) |
| Measuring the gain | The eval adds `context_recall_at_k` and `context_mrr`, computed on the answer's chunks in retrieval-post's order | `recall_at_k` and `mrr` come from retrieval-pre, before reranking, so they can't show a reranker's effect |
