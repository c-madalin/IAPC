package ro.iapc.rag.ingest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.ai.document.Document;
import org.springframework.core.io.Resource;
import ro.iapc.rag.common.MetadataKeys;

/**
 * Turns one PDF into chunks with {@code page} (1-based) and {@code chunk_index} set, numbered from 0 in reading order
 * across the whole document. Both ingestion services use it, so local and remote PDFs are chunked the same way.
 * Callers add the document-level keys with {@link ChunkMetadata}.
 *
 * <p>Text is read page by page with PDFBox's {@link PDFTextStripper} in content-stream order. That keeps a
 * multi-column page in column order and each table row on one line. Spring AI's {@code PagePdfDocumentReader} lays
 * the page out line by line instead, which puts both columns on the same line and interleaves their sentences.
 * {@link TextChunker} then splits each page into overlapping chunks, so a chunk never spans two pages and its
 * {@code page} is exact.
 */
public class PdfChunker {

    private final TextChunker textChunker;

    /** Chunks without overlap. */
    public PdfChunker(int chunkSize) {
        this(chunkSize, 0);
    }

    /**
     * @param chunkSize maximum words per chunk
     * @param chunkOverlap words shared by consecutive chunks of a page; smaller than chunkSize
     */
    public PdfChunker(int chunkSize, int chunkOverlap) {
        this.textChunker = new TextChunker(chunkSize, chunkOverlap);
    }

    public List<Document> chunk(Resource pdf) {
        List<String> pages = readPages(pdf);
        List<Document> chunks = new ArrayList<>();
        int index = 0;
        for (int page = 0; page < pages.size(); page++) {
            for (String text : textChunker.split(pages.get(page))) {
                Map<String, Object> metadata = new HashMap<>();
                metadata.put(MetadataKeys.PAGE, page + 1);
                metadata.put(MetadataKeys.CHUNK_INDEX, index++);
                chunks.add(Document.builder().text(text).metadata(metadata).build());
            }
        }
        if (chunks.isEmpty()) {
            throw new IllegalStateException("No text found in " + pdf.getDescription() + " (a scanned PDF needs OCR)");
        }
        return chunks;
    }

    private static List<String> readPages(Resource pdf) {
        try (PDDocument document = Loader.loadPDF(pdf.getContentAsByteArray())) {
            PDFTextStripper stripper = new PDFTextStripper();
            // A blank line between paragraphs, which TextChunker uses as a block boundary.
            stripper.setParagraphEnd("\n");
            List<String> pages = new ArrayList<>();
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                pages.add(stripper.getText(document));
            }
            return pages;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read PDF " + pdf.getDescription(), e);
        }
    }
}
