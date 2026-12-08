# Configuration

Each service reads `application.yaml`; values in `${VAR:default}` form come from the environment, so Compose (and
`.env`) can set them. Shared defaults for every service are in `rag-platform/src/main/resources/rag-platform-defaults.properties`.

The professor's notes used placeholder names like `APP_CHUNK_SIZE`; this table maps them to what the code reads.

| Env var | Property | Service | Default | Notes |
|---|---|---|---|---|
| `POSTGRES_PASSWORD` | `spring.datasource.password` | ingest-*, retrieval-pre | none, required | |
| `VENDOR_WEBHOOK_SECRET` | `rag.dynamic.webhook-secret` | ingest-dynamic | none, required | HMAC-SHA256 key for `POST /webhooks/vendor`. Empty means every webhook call gets 401 |
| `OLLAMA_BASE_URL` | `rag.store.ollama-base-url`, `rag.answer.ollama-base-url` | ingest-*, retrieval-* | `http://host.docker.internal:11434` in Docker | |
| `EMBEDDING_MODEL` | `rag.store.default-model` | ingest-*, retrieval-pre | `nomic-embed-text` | Model of the index created when none exists. Must be a key in `rag.store.models` |
| (code) | `rag.store.models` | ingest-*, retrieval-pre | `nomic-embed-text: 768`, `mxbai-embed-large: 1024` | Allowed embedding models and their dimensions. Defaults live in `RagStoreProperties` so every service agrees; add new models there |
| `CHAT_MODEL` | `rag.answer.chat-model` | retrieval-post | `qwen2.5:7b` | |
| `CHUNK_SIZE` (was `APP_CHUNK_SIZE`) | `rag.ingest.chunk-size`, `rag.dynamic.chunk-size` | ingest-* | `400` words | Target chunk size |
| `CHUNK_OVERLAP` | `rag.ingest.chunk-overlap`, `rag.dynamic.chunk-overlap` | ingest-* | `50` words | Repeated words between adjacent chunks |
| `INGEST_RESOURCES` | `rag.ingest.resources` | ingest-static | `file:./resources/*.pdf` | `/app/resources` in Docker, mounted read-only |
| `INGEST_SYNC_ON_STARTUP` | `rag.ingest.sync-on-startup` | ingest-static | `false`, `true` in Compose | |
| `RETRIEVAL_TOP_N` | `rag.retrieval.default-top-n` | retrieval-pre | `20` | Candidates before reranking |
| `ACRONYMS_FILE` | `rag.retrieval.acronyms-file` | retrieval-pre | `classpath:acronyms.yml`; `file:/app/config/acronyms.yml` in Compose | Acronym dictionary (Story 3 Task 3), a Spring resource location. Compose mounts `retrieval-pre/src/main/resources/acronyms.yml` there, so an edit only needs `docker compose restart retrieval-pre`. A missing or malformed file stops the service at startup |
| `RETRIEVAL_MAX_QUERY_LENGTH` | `rag.retrieval.max-query-length` | retrieval-pre | `2000` | Longer queries get a 400 before normalization runs |
| `RERANK_TOP_K` (was `APP_RERANK_TOP_K`) | `rag.answer.max-context-chunks` | retrieval-post | `5` | Chunks in the prompt, after reranking |
| `RERANK_ENABLED` | `rag.rerank.enabled` | retrieval-post | `true` | Rerank when the request's `stages.rerank` is null |
| `RERANK_TIMEOUT` | `rag.rerank.timeout` | retrieval-post | `5s` | Past this the candidates keep the vector order. 20 chunks take about 1.6 s on a Ryzen 5 5600H |
| `RERANK_MODEL_DIR` | `rag.rerank.model-dir` | retrieval-post | `./models/ms-marco-MiniLM-L6-v2-233902d`; a volume under `/app/models` in Compose | Where the pinned cross-encoder files are kept. Point it at a folder with `model.onnx` and `tokenizer.json` to run without the network |
| `RERANK_MODEL_DOWNLOAD` | `rag.rerank.download` | retrieval-post | `true` | Download missing model files from Hugging Face at the pinned revision on startup |
| `RERANK_MAX_LENGTH` | `rag.rerank.max-length` | retrieval-post | `512` | Tokens per query and chunk pair. 256 cut the time for 20 chunks from 1.6 s to 0.56 s here, but drops the end of long chunks |
| `RERANK_THREADS` | `rag.rerank.threads` | retrieval-post | `0` (up to 4) | ONNX Runtime threads. 6 was no faster than 4 here |
| `ORT_DISABLE_TELEMETRY` | (ONNX Runtime) | retrieval-post | `1` in Compose and `make dev` | Stops ONNX Runtime's usage telemetry client. The code also turns telemetry events off |
| `INGEST_BLOCK_PRIVATE_NETWORKS` (was `APP_INGEST_BLOCK_PRIVATE_NETWORKS`) | `rag.dynamic.block-private-networks` | ingest-dynamic | `true` | Refuses loopback, private, link-local (cloud metadata), CGNAT, multicast and IPv6 ULA addresses. Only tests turn it off |
| `INGEST_HTTPS_ONLY` | `rag.dynamic.https-only` | ingest-dynamic | `true` | Applies to redirects too. Only tests turn it off |
| `INGEST_ALLOWED_DOMAINS` | `rag.dynamic.allowed-domains` | ingest-dynamic | `en.wikipedia.org,www.cisa.gov,api.github.com,raw.githubusercontent.com` | Exact host names, comma separated. Checked before DNS and again for every redirect |
| `INGEST_ALLOWED_CONTENT_TYPES` | `rag.dynamic.allowed-content-types` | ingest-dynamic | `text/html,application/pdf,text/markdown,text/plain,application/json` | JSON is only for the GitHub folder listing; a JSON page can't be ingested |
| `INGEST_MAX_BYTES` | `rag.dynamic.max-bytes` | ingest-dynamic | `10485760` (10 MiB) | Counted on the body as read, so a missing or false `Content-Length` doesn't get past it. Also the largest file the watcher takes. A dropped file over the limit is skipped, and its stored versions stay |
| `INGEST_CONNECT_TIMEOUT` | `rag.dynamic.connect-timeout` | ingest-dynamic | `5s` | |
| `INGEST_READ_TIMEOUT` | `rag.dynamic.read-timeout` | ingest-dynamic | `20s` | Per socket read and for the whole body |
| `INGEST_MAX_REDIRECTS` | `rag.dynamic.max-redirects` | ingest-dynamic | `3` | Each hop is checked like the first URL |
| `INGEST_GITHUB_API_URL` | `rag.dynamic.github-api-url` | ingest-dynamic | `https://api.github.com` | Lists a repository folder. Unauthenticated, so 60 listings an hour |
| `INGEST_REPO_MAX_FILES` | `rag.dynamic.repo-max-files` | ingest-dynamic | `20` | Most Markdown or text files taken from one folder |
| `INGEST_WATCH_DIR` | `rag.dynamic.watch-dir` | ingest-dynamic | `./watch` | `/app/watch` in Docker, mounted read-only from `./watch` |
| `INGEST_WATCH_INTERVAL` | `rag.dynamic.watch-interval` | ingest-dynamic | `10s` | Time between scans of the drop folder. The target is 30 s from change to ingestion |
| `INGEST_RETRY_MAX_ATTEMPTS` | `rag.dynamic.retry-max-attempts` | ingest-dynamic | `5` | Tries per watcher or webhook job, the first included |
| `INGEST_RETRY_INITIAL_BACKOFF` | `rag.dynamic.retry-initial-backoff` | ingest-dynamic | `2s` | Doubles after each failure, capped at 5 minutes |
| `INGEST_DEDUPE_WINDOW` | `rag.dynamic.dedupe-window` | ingest-dynamic | `1h` | How long a webhook event id counts as already seen |
| `OTEL_ENABLED` | `management.*.export.*.enabled` | all | `false` | `make up-obs` sets it |
| `OTEL_ENDPOINT` | OTLP endpoints | all | `http://localhost:4318` | `http://otel-lgtm:4318` in Docker |
| `EUREKA_URL` | `eureka.client.service-url.defaultZone` | all | `http://localhost:8761/eureka` | |
| `EUREKA_INSTANCE_HOSTNAME` | `eureka.instance.hostname` | all | `localhost` | The service name in Docker, `host.docker.internal` in `make dev` |
| `DB_URL` | `spring.datasource.url` | ingest-*, retrieval-pre | `jdbc:postgresql://localhost:5432/rag` | |

When you add a setting: put it in the module's `application.yaml` as `${ENV_VAR:default}`, add it to `.env.example`
if people will change it, pass it in `compose.yaml` if the container needs it, and add a row here.

## Embedding dimensions

The professor's `EMBEDDING_DIMENSIONS` doesn't exist here. Dimensions are per model in `rag.store.models`, and
each model gets its own table, so switching models means a re-index into a new table, not a schema change.
