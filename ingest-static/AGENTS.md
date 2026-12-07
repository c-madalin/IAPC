# ingest-static (Story 1: static ingestion)

Owner: `<story-1-owner>` (see docs/open-items.md). Port 8082. Package `ro.iapc.rag.ingeststatic`.

Reads PDFs from `rag.ingest.resources` (`./resources` mounted read-only in Docker), chunks and embeds them, and
writes them to the active vector table. It is the only service that runs Flyway (migrations are in
`rag-store/src/main/resources/db/migration`) and it creates the default vector index on startup, so the other
services wait for it to be healthy.

## Code

- `PdfIngestionService`: the pipeline. Skips a file whose checksum matches the manifest, otherwise chunks it with
  rag-ingest's `PdfChunker` as the next version, replaces the document with rag-store's `ChunkWriter`
  (`Retire.DELETE`) and swaps its manifest row. `delete` removes the chunks and the manifest row, then counts orphans.
- `ReindexService`: re-embeds the stored chunks into a new model's table, reconciles, then activates it.
- rag-ingest (also yours, see its `AGENTS.md`): `PdfChunker`, `TextChunker`, `ChunkMetadata`, `Checksums`. Task 1's
  chunking lives there, because ingest-dynamic chunks remote PDFs with the same code.
- `StartupIndexer`: `ensureActiveIndex()` then the optional sync on startup.
- `DocumentController`: `POST /documents/sync`, `DELETE /documents/{docId}` (404 for an unknown document),
  `GET /manifest`, `GET /manifest/reconcile`, `POST /indexes/reindex?model=`.
- From rag-store: `VectorStoreProvider` (stores per table, `createIndex`), `IndexRegistry` (`activate`),
  `ChunkQueries` (counts, ranges, `countOrphans`), `ManifestRepository` (the `ingestion_manifest` table, shared with
  ingest-dynamic; you still own its schema). `replace` keeps one row per static document; `upsert` keeps every
  version, for ingest-dynamic.

## Tasks (full criteria in docs/epic-1-tasks.md)

- [ ] 1.1 Structure-aware chunking with overlap; tables and multi-column PDFs; full metadata on every chunk; chunk
  size, overlap and model configurable; re-run creates no duplicates; manual check of 20 random chunks (run
  `scripts/sample-chunks.sh`, record the result in `docs/story-1-chunk-check.md`, then tick this).
- [x] 1.2 Checksum comparison skips unchanged files; atomic replacement (queries never see a mix or nothing);
  failure mid-update keeps the previous version; test for the chunk count after update.
- [x] 1.3 Delete by `doc_id`; deleted content no longer retrieved; orphan check reports zero; deleting a missing
  document is safe with a clear message (404 today).
- [x] 1.4 Manifest records doc_id, checksum, version, timestamp, model, chunk count; reconciliation script shows zero
  drift; full re-index with a different embedding model on the sample set.

Hints: an orphan is a vector with no manifest row, or a staged chunk (`staged_version`) a crashed write left behind.
`reconcile` sums the difference per document, so one document with too many chunks can't hide another with too few.
For re-index, re-embed the stored chunk text from the active table into `VectorStoreProvider.createIndex(model)`'s
table, reconcile, then `IndexRegistry.activate` (docs/decisions.md, 2026-11-22).

## Tests

`DocumentControllerIT` and `StaticIngestionIT` (Testcontainers, fake embeddings) show the pattern.
`StaticIngestionIT` ingests the test sample set in `src/test/resources/sample-set` (a handbook PDF plus the table
and multi-column fixtures), and covers skip, update, failed update, delete and orphans, and reconcile.
`PdfChunkerTest` in rag-ingest reads the table and multi-column fixtures from its own `src/test/resources/pdfs/`.
Keep test fixtures out of `./resources`. The running stack and the eval ingest that folder.
