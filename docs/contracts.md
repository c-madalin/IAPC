# Service contracts

The Java records in `rag-common/src/main/java/ro/iapc/rag/common/api` are the source of truth; this page explains
them. Fields may be added freely. Renaming or removing one breaks other services: agree it with the team first.
Errors are RFC 9457 problem responses (`application/problem+json`) with `status` and `detail`.

## Shared types

`Chunk`: `id`, `docId`, `version`, `source`, `page`, `chunkIndex`, `text`, `score`, `similarity`.

- `similarity` is the cosine similarity to the query (0 to 1, higher is closer). The vector search sets it and no
  later stage changes it. After multi-query it is the highest similarity over all query variants. retrieval-post's
  `topSimilarity` and the "I don't know" threshold use it.
- `score` is the ranking score of the last stage that ordered the chunks: the similarity out of the plain vector
  search, the fused score after multi-query, the reranker score after reranking. Only compare scores from the same
  stage.

`Stages`: `expand`, `rerank`, `stitch`, each a nullable boolean. `null` means "use the service default". The eval
sets them to measure the pipeline with and without each stage.

`Citation`: `docId`, `source`, `version`, `page`.

## rag-api

`POST /api/ask` (public, through the gateway). Body `{"query": "...", "stages": {...}}`. Every URL query parameter
is a metadata filter, forwarded untouched to retrieval-pre, for example `POST /api/ask?source=policy.pdf`.

Response: `answer`, `citations[]`, `refused`, `rankedChunks[]`, `topSimilarity`, `normalizedQuery`, `timingsMs`
(stage name to milliseconds). 400 for a blank query or an invalid filter, 502 when a stage fails.

## retrieval-pre (Story 3)

`POST /retrieve`. Body `{"query", "rawFilters": {"field": ["value", ...]}, "topN", "stages"}`. Returns
`{"chunks": [...], "normalizedQuery"}`, best first. 400 for a blank query or invalid filters. The 400 for invalid
filters must list the valid fields (Story 3 Task 1). Without filters, only chunks with `is_latest == true` are
searched. Until Story 3 Task 1 parses filters, two fields are accepted, each with exactly one value: `version`
searches that version instead of the latest (Story 2 Task 2), and `doc_id` narrows the search to one document. Any
other field is a 400. Through rag-api: `POST /api/ask?version=1&doc_id=drop:laptop-policy.md`.

`GET /chunks/neighbors?docId=&version=&index=&window=1`. Chunks of the same document version with `chunkIndex`
in `[index - window, index + window]`, ordered by index. `version` is optional; without it, chunks of every
published version match, so retrieval-post should pass the chunk's version. Chunks still being written never match.
`window` is 0 to 10.

## retrieval-post (Story 4)

`POST /answer`. Body `{"query", "chunks": [...], "stages"}`. Returns `{"answer", "citations", "refused",
"rankedChunks", "topSimilarity"}`. `rankedChunks` is what the answer was grounded on, in final order. The skeleton
refuses without calling the model when there are no chunks.

## ingest-static (Story 1)

- `POST /documents/sync`: ingests every PDF in `rag.ingest.resources`, returns the manifest entries written. A
  failing file is logged and skipped.
- `DELETE /documents/{docId}`: removes all chunks of the document, 404 if it has none.
- `GET /manifest`: every manifest row: `docId`, `version`, `source`, `sourceType` (`STATIC` or `DYNAMIC`),
  `checksum`, `embeddingModel`, `tableName`, `chunkCount`, `ingestedAt`. Rows written by ingest-dynamic show up here
  too.
- `GET /manifest/reconcile`: compares manifest chunk counts with the active vector table and returns the index,
  entry count, manifest count, actual count and drift.
- `POST /indexes/reindex?model=<embedding-model>`: copies latest chunks into a new vector table, reconciles it and
  activates it only when there is no drift.

## ingest-dynamic (Story 2)

- `POST /sources`: body `{"sources": [{"url": "https://..."}, {"repo": "owner/name", "ref": "main", "path": "docs"}]}`.
  A `url` is a page or a remote file (HTML, PDF, Markdown or plain text). A `repo` ingests the Markdown and text
  files in one folder of a GitHub repository (`ref` defaults to `main`, `path` to `docs`). Every source is
  ingested now, and the response lists one result per document: `source`, `docId`, `version`, `status`
  (`INGESTED`, `UNCHANGED` or `FAILED`), `chunks`, `error`. A failed source, a `null` entry included, doesn't stop
  the others. A blank field counts as absent. 400 for an empty list.
- `DELETE /sources?docId=...`: removes every version of a dynamic document and its manifest rows. 400 for a doc id
  that doesn't start with `web:`, `repo:` or `drop:`, so ingest-static documents can't be deleted here. 404 if it has
  no chunks.
- `POST /webhooks/vendor`: header `X-Signature: sha256=<hex>`, the HMAC-SHA256 of the raw body under
  `VENDOR_WEBHOOK_SECRET`. Body `{"id": "evt-1", "url": "..."}` or `{"id": ..., "repo": ..., "ref": ..., "path": ...}`.
  The event id can also come in `X-Event-Id`. 401 for a missing or wrong signature, 400 for a bad body or a URL the
  controls refuse, 202 with `{"eventId", "status": "queued", "jobId"}` when queued, 200 with `"status": "duplicate"`
  for an event id seen within `INGEST_DEDUPE_WINDOW`. The job fails if any file of a `repo` event fails, so the
  queue retries a 5xx or a timeout and the job doesn't end `DONE` with files missing.
- `GET /jobs`, `GET /jobs/{id}`: watcher and webhook jobs, newest first: `id`, `key` (`ingest:<doc id>` or
  `delete:<doc id>` for the watcher, the URL or `repo:<owner>/<name>@<ref>/<path>` for a webhook),
  `trigger` (`watcher:added`, `watcher:changed`, `watcher:deleted`, `webhook:<event id>`), `state` (`QUEUED`,
  `RUNNING`, `RETRYING`, `DONE`, `FAILED`), `attempts`, `lastError`, `updatedAt`. Kept in memory, last 200.

Chunks of dynamic documents carry `source_url` (for fetched sources), `fetched_at` and `valid_from`. Pages and
Markdown have no `page`. Doc ids are `web:<normalized URL>`, `repo:<owner>/<repo>/<path>` and `drop:<file name>`.

## Through the gateway

Each service is also reachable as `http://localhost:8080/<service-id>/<path>`, for example
`/retrieval-pre/retrieve` or `/ingest-static/manifest`. Story 3 Task 1's Postman collection should use these URLs.
