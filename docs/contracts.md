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
is a metadata filter, forwarded untouched to retrieval-pre, for example `POST /api/ask?source=policy.pdf` (syntax
under retrieval-pre).

Response: `answer`, `citations[]`, `refused`, `rankedChunks[]`, `topSimilarity`, `normalizedQuery`, `timingsMs`
(stage name to milliseconds). 400 for a blank query or an invalid filter, 502 when a stage fails.

## retrieval-pre (Story 3)

`POST /retrieve`. Body `{"query", "rawFilters": {"field": ["value", ...]}, "topN", "stages"}`. Returns
`{"chunks": [...], "normalizedQuery"}`, best first. `normalizedQuery` is the text that was embedded and searched.
400 for a blank query, a query over `rag.retrieval.max-query-length` characters (2000), or invalid filters.

Normalization (Story 3 Task 2) runs these rules in order: Unicode NFKC, invisible characters to spaces, collapse
whitespace, strip polite openings ("Hi,", "please", "could you tell me", "I'd like to know", "do you know if" and
similar), strip trailing `?`, `!` and polite closings ("please", "thanks"). The case is kept. A query that the rules
would empty (for example "please?") is searched as sent, trimmed.

Acronym expansion (Story 3 Task 3) runs after normalization. Every acronym from the dictionary
(`retrieval-pre/src/main/resources/acronyms.yml`) that appears as a whole word, case-sensitive, gets its full form
appended in brackets, at most 5 per query: `Is MFA mandatory` is searched as
`Is MFA mandatory (Multi-Factor Authentication)`. A full form already in the query isn't added again, and a query
without acronyms is searched unchanged.

Filters (Story 3 Task 1). Each key of `rawFilters` is `field` or `field[op]`, and each value list holds strings:

| Field | Type | Operators |
|---|---|---|
| `doc_id` | text | `eq`, `ne`, `in` |
| `source` | text | `eq`, `ne`, `in` |
| `version` | text | `eq`, `in` |
| `page` | whole number | `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in` |

- No operator means `eq`. Several values under one key are OR; for `ne` they mean "none of these". `in` also splits
  a value on commas.
- Different keys are AND, so `page[gte]=2&page[lte]=5` is a range.
- Without filters, only chunks with `is_latest == true` are searched. With filters, `is_latest == true` is ANDed
  in, unless a key is on `version`: then the named versions are searched instead (Story 2 Task 2).
- Limits: 10 keys, 20 values per key, 200 characters per value.
- Anything else is a 400 whose `detail` names the problem and lists the valid fields with their operators, for
  example `Invalid filter: unknown filter field 'is_latest'. Valid fields: doc_id (eq, ne, in), ...`.

Through rag-api the same keys are URL query parameters: `POST /api/ask?source=a.pdf&source=b.pdf&page[gte]=3`.
rag-api's Tomcat accepts unencoded brackets (`server.tomcat.relaxed-query-chars`); `%5B` and `%5D` work too. The
Postman collection in `docs/postman/` has an example of each.

`GET /chunks/neighbors?docId=&version=&index=&window=1`. Chunks of the same document version with `chunkIndex`
in `[index - window, index + window]`, ordered by index. `version` is optional; without it, chunks of every
published version match, so retrieval-post should pass the chunk's version. Chunks still being written never match.
`window` is 0 to 10.

## retrieval-post (Story 4)

`POST /answer`. Body `{"query", "chunks": [...], "stages"}`. Returns `{"answer", "citations", "refused",
"rankedChunks", "topSimilarity"}`. `rankedChunks` is what the answer was grounded on, in final order. It refuses
without calling the model when there are no chunks.

Reranking (Story 4 Task 1): unless `stages.rerank` is `false` (or `rag.rerank.enabled` is off and the request
doesn't ask), the cross-encoder scores every candidate against the query. The best `max-context-chunks` (5) go into
the prompt, each with the cross-encoder's score (0 to 1) in `score`; `similarity` keeps the vector value. If the
reranker isn't loaded, fails or takes longer than `rag.rerank.timeout`, the candidates keep retrieval-pre's order and
`score`.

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
`/retrieval-pre/retrieve` or `/ingest-static/manifest`. `docs/postman/iapc-all.postman_collection.json` calls every
endpoint this way.
