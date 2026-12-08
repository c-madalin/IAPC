# Story 1 Task 2: document updates

## Purpose

Detect changed PDFs, skip unchanged files and replace old chunks without exposing a partial update to searches.

## Flow

1. `ingest-static` calculates the PDF's SHA-256 checksum and reads the latest manifest entry for its `doc_id` and active index.
2. It skips the file when its checksum and embedding model match the manifest and the stored chunk count matches the manifest.
3. For a changed file, it creates the next version and chunks the PDF.
4. `ChunkWriter` stages the new chunks with `staged_version`, so normal searches do not return them. Embedding happens before the publish transaction.
5. In one transaction, `ChunkWriter` deletes the old static chunks and publishes the staged chunks as latest. The manifest is replaced after the write succeeds.

If staging or embedding fails, the writer removes staged chunks and leaves the old published chunks intact. If publishing finds an unexpected number of staged chunks, the transaction rolls back.

## Verification

`StaticIngestionIT` covers skipping an unchanged file, replacing chunks after a change, and preserving the previous version when embedding fails. `ChunkWriterIT` covers staged chunks, failed embedding and rollback during publish.

## Relevant code

- [PdfIngestionService](../ingest-static/src/main/java/ro/iapc/rag/ingeststatic/PdfIngestionService.java)
- [ChunkWriter](../rag-store/src/main/java/ro/iapc/rag/store/ChunkWriter.java)
- [StaticIngestionIT](../ingest-static/src/test/java/ro/iapc/rag/ingeststatic/StaticIngestionIT.java)
- [ChunkWriterIT](../rag-store/src/test/java/ro/iapc/rag/store/ChunkWriterIT.java)
