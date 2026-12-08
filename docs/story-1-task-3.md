# Story 1 Task 3: document deletion

## Purpose

Delete a static document's chunks by its stable `doc_id` and check for leftover vectors.

## Flow

1. Send `DELETE /ingest-static/documents/{docId}` through the gateway.
2. `DocumentController` calls `PdfIngestionService.delete`.
3. The service counts and deletes matching chunks from the active vector table, removes the matching manifest entry, then counts orphaned vectors.
4. The response reports the document ID, removed chunk count and orphan count. If no chunks matched, the endpoint returns `404` with a message naming the ID.

The orphan check covers vectors without a matching manifest entry and staged chunks left by an interrupted write.

## Verification

`StaticIngestionIT` checks that deletion removes the document from similarity search and leaves no orphans. `DocumentControllerIT` checks the endpoint response for a missing document.

## Relevant code

- [DocumentController](../ingest-static/src/main/java/ro/iapc/rag/ingeststatic/DocumentController.java)
- [PdfIngestionService](../ingest-static/src/main/java/ro/iapc/rag/ingeststatic/PdfIngestionService.java)
- [ChunkQueries](../rag-store/src/main/java/ro/iapc/rag/store/ChunkQueries.java)
- [StaticIngestionIT](../ingest-static/src/test/java/ro/iapc/rag/ingeststatic/StaticIngestionIT.java)
