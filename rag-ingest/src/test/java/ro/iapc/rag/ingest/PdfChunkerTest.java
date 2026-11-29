package ro.iapc.rag.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import ro.iapc.rag.common.MetadataKeys;

class PdfChunkerTest {

    private static String textOf(List<Document> chunks) {
        return String.join("\n", chunks.stream().map(Document::getText).toList());
    }

    @Test
    void numbersChunksInReadingOrderWithTheirPage() {
        List<Document> chunks = new PdfChunker(400).chunk(new ClassPathResource("pdfs/scope_roles.pdf"));

        assertThat(chunks).isNotEmpty();
        int previousPage = 1;
        for (int i = 0; i < chunks.size(); i++) {
            var metadata = chunks.get(i).getMetadata();
            assertThat(metadata).containsEntry(MetadataKeys.CHUNK_INDEX, i).containsKey(MetadataKeys.PAGE);
            int page = (int) metadata.get(MetadataKeys.PAGE);
            assertThat(page).isGreaterThanOrEqualTo(previousPage);
            previousPage = page;
            assertThat(chunks.get(i).getText()).isNotBlank();
        }
    }

    @Test
    void smallerChunkSizeGivesMoreChunks() {
        var pdf = new ClassPathResource("pdfs/scope_roles.pdf");

        assertThat(new PdfChunker(100).chunk(pdf))
                .hasSizeGreaterThan(new PdfChunker(800).chunk(pdf).size());
    }

    @Test
    void producesNoGarbledCharacters() {
        for (String file : List.of("scope_roles.pdf", "table.pdf", "multicolumn.pdf")) {
            List<Document> chunks = new PdfChunker(400, 50).chunk(new ClassPathResource("pdfs/" + file));

            assertThat(textOf(chunks))
                    .as(file)
                    .doesNotContain("\uFFFD")
                    .doesNotContainPattern("[\\p{Cntrl}&&[^\\n\\t]]");
        }
    }

    @Test
    void failsOnAFileThatIsNotAPdf() {
        var notPdf = new ByteArrayResource("plain text".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> new PdfChunker(400).chunk(notPdf)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void rejectsANonPositiveChunkSize() {
        assertThatThrownBy(() -> new PdfChunker(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOverlapAtOrAboveChunkSize() {
        assertThatThrownBy(() -> new PdfChunker(4, 4)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsTableFixtureWithEachRowOnOneLine() {
        List<Document> chunks = new PdfChunker(400, 50).chunk(new ClassPathResource("pdfs/table.pdf"));

        assertThat(chunks).isNotEmpty();
        assertThat(chunks.stream()
                        .map(Document::getText)
                        .anyMatch(text -> text.contains("Response time") && text.contains("Security team")))
                .isTrue();
        // Every row keeps its cells together on one line instead of being merged with the next row.
        assertThat(textOf(chunks).lines())
                .contains("Medium Twenty-four hours Security team", "High One hour Security team and management");
    }

    @Test
    void readsMultiColumnFixtureOneColumnAfterTheOther() {
        List<Document> chunks = new PdfChunker(400, 50).chunk(new ClassPathResource("pdfs/multicolumn.pdf"));
        String text = textOf(chunks);

        assertThat(chunks).isNotEmpty();
        // Left column ends with "fifteen minutes", right column starts with "Administrators". Read line by line
        // across the page, the two columns would be interleaved and "Administrators" would come first.
        assertThat(text).contains("twelve characters", "fifteen minutes", "Administrators");
        assertThat(text.indexOf("twelve characters")).isLessThan(text.indexOf("fifteen minutes"));
        assertThat(text.indexOf("fifteen minutes")).isLessThan(text.indexOf("Administrators"));
    }
}
