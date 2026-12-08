# Story 1 Task 4: manifest and re-indexing

## Purpose

Track ingested documents and check that manifest counts match the vector table. Re-indexing lets the system move to another configured embedding model.

## Manifest and reconciliation

The manifest records the document ID, version, source, source type, checksum, embedding model, vector table, chunk count and ingestion time. `GET /ingest-static/manifest` lists entries. `GET /ingest-static/manifest/reconcile` compares manifest counts with chunks in the active index and reports drift.

Run `scripts/reconcile.sh` against a running stack to call the reconciliation endpoint through the gateway.

## Re-index flow

1. Call `POST /ingest-static/indexes/reindex?model=<embedding-model>`.
2. `ReindexService` creates an inactive vector table for the configured model.
3. It reads the latest chunks from the current index and adds them to the new table. Adding them generates embeddings with the new model.
4. It copies manifest entries for the new index and reconciles the manifest counts against the new table.
5. It activates the new index only when reconciliation reports zero drift. The previous index remains available.

The current implementation copies latest chunks. That matches static documents, which keep one published version. Re-indexing dynamic documents with historical versions is outside this task's verified behavior.

## Verification

`ManifestRepositoryIT` checks manifest storage and reconciliation. `VectorStoreProviderIT` checks index creation and model switching. `DocumentControllerIT` checks reconciliation and re-indexing through the API. `StaticIngestionIT` checks that the manifest has no drift after sample ingestion.

## Relevant code

- [ReindexService](../ingest-static/src/main/java/ro/iapc/rag/ingeststatic/ReindexService.java)
- [DocumentController](../ingest-static/src/main/java/ro/iapc/rag/ingeststatic/DocumentController.java)
- [ManifestRepository](../rag-store/src/main/java/ro/iapc/rag/store/ManifestRepository.java)
- [VectorStoreProvider](../rag-store/src/main/java/ro/iapc/rag/store/VectorStoreProvider.java)
- [reconcile.sh](../scripts/reconcile.sh)
