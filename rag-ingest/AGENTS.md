# rag-ingest (Story 1, shared)

Owner: `<story-1-owner>`. Package `ro.iapc.rag.ingest`. A plain library with no Spring configuration. Only
ingest-static and ingest-dynamic depend on it, so the retrieval services don't carry PDF libraries.

Chunking lives here so local PDFs (Story 1) and remote PDFs (Story 2 Task 1) come out the same, and the eval numbers
don't depend on which service ingested a document.

- `PdfChunker`: PDF to chunks with `page` (1-based) and `chunk_index`. Reads each page with PDFBox in content-stream
  order, so a multi-column page stays in column order and a table row stays on one line (Spring AI's page reader lays
  the page out line by line and mixes the columns), then hands the text to `TextChunker`.
- `TextChunker`: plain-text splitting, no PDF or Spring types. Chunks of at most `chunkSize` words, each starting with
  the last `chunkOverlap` words of the previous one; paragraphs and headings stay together, a long block is cut at
  line breaks before words, hyphenated line ends are joined and ligatures normalised. Sizes are in words.
- `ChunkMetadata`: the document-level keys (`doc_id`, `version`, `source`, `checksum`, `is_latest`,
  `embedding_model`), written onto each chunk.
- `Checksums`: SHA-256 hex of a resource or bytes.

Write the chunks with rag-store's `ChunkWriter`, not with `VectorStore.add` directly.

Changing main code here changes the pipeline hash, so run `make eval` (see the `eval-regression` skill).

## Tests

Plain JUnit, no Spring and no Docker. `PdfChunkerTest` reads `scope_roles.pdf`, `table.pdf` and `multicolumn.pdf` from
`src/test/resources/pdfs/`; `TextChunkerTest` covers overlap, headings, tables, long lines and bad input.
