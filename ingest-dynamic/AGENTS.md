# ingest-dynamic (Story 2: dynamic ingestion)

Owner: `<story-2-owner>`. Port 8083. Package `ro.iapc.rag.ingestdynamic`.

Ingests content from the internet (pages, remote files, third-party repository docs), keeps old versions, reacts
to file changes and vendor webhooks. docs/contracts.md lists the endpoints, docs/architecture.md describes the fetch
path, and docs/configuration.md the `rag.dynamic.*` settings.

**Security first.** Every fetch goes through `SafeFetcher`. Never add another HTTP client or a fetch that skips
`UrlGuard`, and never turn off `block-private-networks` or `https-only` outside tests.

## Code

- `SourceController`: `POST /sources`, `DELETE /sources?docId=`, `POST /webhooks/vendor`, `GET /jobs`.
- `UrlGuard`: scheme, user info and host allowlist (`checkUrl`), then DNS resolved once with every address checked
  (`resolve`). `SafeFetcher` plugs `resolve` into Apache HttpClient's `DnsResolver`, follows redirects itself and
  enforces timeouts, the byte limit and the content-type allowlist.
- `ContentSanitizer`: HTML to text without scripts or page chrome; active HTML stripped from Markdown.
- `DynamicIngestionService`: fetch, clean, chunk (rag-ingest's `PdfChunker` and `TextChunker`), then rag-store's
  `ChunkWriter` with `Retire.FLAG` and `ManifestRepository.upsert`, one row per version. Skips a source whose
  checksum matches the latest version.
- `IngestionJobs`: in-memory queue with de-duplication and retries. `DropFolderWatcher` polls `rag.dynamic.watch-dir`.
  `WebhookVerifier` checks the HMAC and remembers event ids.
- Doc ids come from `DocIds`: `web:<normalized URL>`, `repo:<owner>/<repo>/<path>`, `drop:<file name>`.

## Tasks (full criteria in docs/epic-1-tasks.md)

- [x] 2.1 Web page, remote PDF and one repo's docs ingested; boilerplate removed; URL and fetch date in metadata;
  one failed source logged without stopping the batch.
- [x] 2.2 New version keeps old chunks with `is_latest=false` and `valid_from`; default query returns latest only;
  explicit version returns older content; test with two versions. This needs retrieval-pre to filter on
  `is_latest` by default; coordinate with the Story 3 owner.
- [x] 2.3 Watcher detects add/change/delete within 30 s; webhook verifies HMAC and returns 401 on a bad signature;
  valid notification triggers ingestion; duplicates deduped; failed jobs retry with backoff and are logged.
- [x] 2.4 SSRF protection, domain allowlist, HTTPS only, timeout, size and content-type limits, script
  stripping, documented negative tests for each control (docs/testing.md).

## Tests

Plain unit tests cover the controls (`UrlGuardTest`, `SafeFetcherTest`, `ContentSanitizerTest`), the webhook
(`WebhookVerifierTest`), the queue (`IngestionJobsTest`) and the watcher (`DropFolderWatcherTest`).
`DynamicIngestionIT` runs the endpoints against pgvector and a local `HttpServer` that plays the web, a PDF host and
the GitHub API. docs/testing.md maps each Task 4 control to its negative test. Never hit the real internet from
tests: use a local HTTP server and allowlist only it.
