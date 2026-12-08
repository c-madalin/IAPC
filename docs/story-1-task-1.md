# Story 1 Task 1: PDF ingestion

## Purpose

Turn local PDFs into searchable chunks with stable document identifiers and metadata.

## Flow

1. `ingest-static` finds PDFs matching `rag.ingest.resources`. It can run this sync at startup or through `POST /documents/sync`.
2. `PdfChunker` reads the PDF page by page with PDFBox. It assigns each chunk a 1-based page number and a document-wide `chunk_index`.
3. `TextChunker` splits page text into chunks within the configured word limit. It keeps paragraphs and headings together when they fit, preserves table rows where possible, and adds up to the configured overlap when the next chunk has room.
4. `ChunkMetadata` adds `doc_id`, `version`, `source`, `checksum`, `is_latest` and `embedding_model`. Page and chunk index come from `PdfChunker`.
5. `rag-store` sends each chunk to the configured Ollama embedding model and stores the text, metadata and vector in the active pgvector table.

Static document IDs use `static:<filename>`. The checksum is SHA-256 of the PDF.

## Configuration

`CHUNK_SIZE` defaults to 400 words, `CHUNK_OVERLAP` to 50 words and `EMBEDDING_MODEL` to `nomic-embed-text`. The default embedding model produces 768-dimensional vectors. The allowed models and dimensions are listed in `rag.store.models`.

## Verification

`PdfChunkerTest` covers page and chunk ordering, tables, multi-column PDFs, malformed input and text cleanup. `StaticIngestionIT` checks end-to-end ingestion and metadata. `DocumentControllerIT` checks that syncing the same sample files again does not create duplicates.

The separate manual review of 20 random chunks is documented in [story-1-chunk-check.md](./story-1-chunk-check.md). Its result table must be filled in after the manual review.

## Relevant code

- [PdfIngestionService](../ingest-static/src/main/java/ro/iapc/rag/ingeststatic/PdfIngestionService.java)
- [PdfChunker](../rag-ingest/src/main/java/ro/iapc/rag/ingest/PdfChunker.java)
- [TextChunker](../rag-ingest/src/main/java/ro/iapc/rag/ingest/TextChunker.java)
- [ChunkMetadata](../rag-ingest/src/main/java/ro/iapc/rag/ingest/ChunkMetadata.java)
- [ChunkWriter](../rag-store/src/main/java/ro/iapc/rag/store/ChunkWriter.java)
