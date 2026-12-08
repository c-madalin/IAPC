# ingest-dynamic: Story 2, dynamic ingestion

ingest-dynamic (port 8083) ingests content from the internet: web pages, remote PDFs and the docs folder of a
GitHub repository. It keeps every version of a document, picks up files from a drop folder, and ingests on a
signed vendor webhook. All four tasks of Story 2 are implemented.

Every fetch goes through `SafeFetcher`, which checks each URL with `UrlGuard` first. Don't add another HTTP client.

## Task 2.1: web pages, remote files and repository docs

`POST /sources` takes a list of sources and ingests each one before it returns:

```
POST /sources
{"sources": [
  {"url": "https://en.wikipedia.org/wiki/Server-side_request_forgery"},
  {"url": "https://www.cisa.gov/<path-to-a-fact-sheet>.pdf"},
  {"repo": "ossf/scorecard", "ref": "main", "path": "docs"}
]}
```

A `url` can point at HTML, PDF, Markdown or plain text. A `repo` ingests the Markdown and text files in one folder,
at most 20 of them. `ref` defaults to `main` and `path` to `docs`.

`ContentSanitizer` cleans the text before chunking. For HTML it drops scripts, styles, frames, forms and embedded
objects, then the page chrome: `nav`, `header`, `footer`, `aside`, and elements whose class or id names a menu,
sidebar, cookie banner, share bar or similar. For Markdown it removes active HTML tags and `javascript:` links and
keeps the text. PDFs go through rag-ingest's `PdfChunker`, the same chunker ingest-static uses.

Each chunk carries `source_url`, `fetched_at` and `valid_from`. The response has one result per document with its
`docId`, `version`, status (`INGESTED`, `UNCHANGED` or `FAILED`), chunk count and error. A failed source is logged
and the rest of the batch goes on.

Doc ids come from `DocIds`: `web:<normalized URL>`, `repo:<owner>/<repo>/<path>` and `drop:<file name>`.
`DELETE /sources?docId=...` removes every version of a dynamic document. It refuses ids from ingest-static.

## Task 2.2: versions

The first ingestion of a document is version `1`. A later one compares the SHA-256 of the cleaned text (of the bytes
for a PDF) with the latest version. The same checksum means `UNCHANGED` and nothing is written. A different one
writes version `2`, and so on.

rag-store's `ChunkWriter` writes the new chunks hidden, then in one short transaction marks the old chunks
`is_latest=false` and publishes the new ones. Queries never see a mix of versions or an empty result. Each version
gets its own manifest row.

retrieval-pre adds `is_latest == true` to every search that doesn't filter on `version`. To get older content, ask
for it:

```
POST /api/ask?doc_id=web:https://en.wikipedia.org/wiki/Server-side_request_forgery&version=1
```

## Task 2.3: drop folder and webhook

`DropFolderWatcher` scans `INGEST_WATCH_DIR` every 10 s. It compares each file's size and modification time with
the last scan and queues an ingest job for an added or changed file, or a delete job for a removed one. It picks up
`.pdf`, `.md`, `.markdown`, `.txt`, `.html` and `.htm` files. It polls instead of using `WatchService` because file
events from a bind-mounted folder don't reliably reach a container on macOS and Windows. Compose mounts `./watch`
read-only at `/app/watch`.

`POST /webhooks/vendor` takes `{"id": "evt-1", "url": "..."}` or `{"id": ..., "repo": ..., "ref": ..., "path": ...}`.
The `X-Signature: sha256=<hex>` header carries the HMAC-SHA256 of the raw body under `VENDOR_WEBHOOK_SECRET`, the
scheme GitHub uses. The service answers:

- 401 for a missing or wrong signature, and for every call while the secret is empty.
- 400 for a bad body or a URL the controls refuse.
- 202 with a `jobId` when it queues the job.
- 200 with `"status": "duplicate"` for an event id it saw in the last hour.

`IngestionJobs` runs the watcher and webhook jobs. It drops a duplicate of a job that is still waiting, and retries
a failed job up to 5 times, starting with a 2 s wait that doubles each time. It logs each failure. It doesn't retry
a URL the controls refused. `GET /jobs` lists the last 200 jobs with their state, attempts and last error.

The queue and the seen event ids live in memory. A restart loses waiting retries, as `docs/open-items.md` notes.

## Task 2.4: fetch controls

`UrlGuard` and `SafeFetcher` apply these controls on every fetch, redirects included:

- HTTPS only.
- Exact host names from `INGEST_ALLOWED_DOMAINS`. Any other host, IP literals included, is refused before the DNS
  lookup.
- One DNS lookup. If any address is loopback, private, link-local, the cloud metadata address, CGNAT, multicast or
  IPv6 ULA, the host is refused. The connection then uses the addresses that were checked, so a second lookup can't
  swap in an internal one.
- Redirects followed by hand, each hop checked again, at most 3.
- 5 s to connect and 20 s to read.
- At most 10 MiB per body, with or without a `Content-Length` header.
- Only the content types in `INGEST_ALLOWED_CONTENT_TYPES`.

`INGEST_BLOCK_PRIVATE_NETWORKS` and `INGEST_HTTPS_ONLY` exist for tests. Never turn them off anywhere else.
`docs/testing.md` maps each control to its negative test.

## Settings

| Env var | Default | Meaning |
|---|---|---|
| `VENDOR_WEBHOOK_SECRET` | empty | HMAC key for the webhook. Compose refuses to start without it |
| `INGEST_ALLOWED_DOMAINS` | `en.wikipedia.org,www.cisa.gov,api.github.com,raw.githubusercontent.com` | Hosts the service may fetch from |
| `INGEST_ALLOWED_CONTENT_TYPES` | `text/html,application/pdf,text/markdown,text/plain,application/json` | Accepted response types |
| `INGEST_HTTPS_ONLY` | `true` | Refuse plain HTTP |
| `INGEST_BLOCK_PRIVATE_NETWORKS` | `true` | Refuse internal addresses |
| `INGEST_MAX_BYTES` | `10485760` | Largest body, 10 MiB |
| `INGEST_CONNECT_TIMEOUT` | `5s` | Connect timeout |
| `INGEST_READ_TIMEOUT` | `20s` | Read timeout |
| `INGEST_MAX_REDIRECTS` | `3` | Redirect hops |
| `INGEST_REPO_MAX_FILES` | `20` | Files per repository folder |
| `INGEST_WATCH_DIR` | `./watch` | Drop folder |
| `INGEST_WATCH_INTERVAL` | `10s` | Time between scans |
| `INGEST_RETRY_MAX_ATTEMPTS` | `5` | Tries per job |
| `INGEST_RETRY_INITIAL_BACKOFF` | `2s` | First retry wait, doubled each time |
| `INGEST_DEDUPE_WINDOW` | `1h` | How long the webhook remembers an event id |

`docs/configuration.md` lists the rest, and `docs/contracts.md` has the full request and response shapes.

## Tests

```
./mvnw -pl ingest-dynamic -am test    # UrlGuardTest, SafeFetcherTest, ContentSanitizerTest, WebhookVerifierTest,
                                      # IngestionJobsTest, DropFolderWatcherTest, DocIdsTest
make it                               # DynamicIngestionIT, against pgvector in Testcontainers
```

`DynamicIngestionIT` runs a local `HttpServer` in place of the web page, the PDF host and the GitHub API. No test
touches the internet. The reasons behind each choice are in `docs/decisions.md` (2026-12-05, Story 2).

## Still to do

- Agree the numeric targets (watcher interval, retries, limits) and the domain allowlist with the product owner
  (`docs/open-items.md`).
- Add Story 2 questions to the golden set. They need web content the eval can ingest without the internet.
