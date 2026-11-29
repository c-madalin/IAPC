package ro.iapc.rag.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class TextChunkerTest {

    /** 6 paragraphs of 40 words: word0 ... word239. */
    private static String sixParagraphs() {
        StringBuilder text = new StringBuilder();
        for (int p = 0; p < 6; p++) {
            for (int i = 0; i < 40; i++) {
                text.append("word").append(p * 40 + i).append(' ');
            }
            text.append("\n\n");
        }
        return text.toString();
    }

    private static int words(String text) {
        return text.isBlank() ? 0 : text.strip().split("\\s+").length;
    }

    @Test
    void repeatsConfiguredOverlapAtAdjacentChunkBoundary() {
        List<String> chunks = new TextChunker(4, 2).split("one two three four five six seven eight nine ten");

        assertThat(chunks)
                .containsExactly(
                        "one two three four", "three four five six", "five six seven eight", "seven eight nine ten");
    }

    @Test
    void chunksStayWithinTheSizeAndLoseNoWord() {
        List<String> chunks = new TextChunker(76, 15).split(sixParagraphs());

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk -> assertThat(words(chunk)).isLessThanOrEqualTo(76));
        Set<String> seen = new HashSet<>();
        chunks.forEach(chunk -> seen.addAll(Arrays.asList(chunk.split("\\s+"))));
        for (int i = 0; i < 240; i++) {
            assertThat(seen).contains("word" + i);
        }
    }

    @Test
    void eachChunkStartsWithTheTailOfThePreviousOne() {
        List<String> chunks = new TextChunker(76, 15).split(sixParagraphs());

        for (int i = 1; i < chunks.size(); i++) {
            String[] previous = chunks.get(i - 1).split("\\s+");
            String[] current = chunks.get(i).split("\\s+");
            for (int k = 0; k < 15; k++) {
                assertThat(current[k]).isEqualTo(previous[previous.length - 15 + k]);
            }
        }
    }

    @Test
    void zeroOverlapRepeatsNothing() {
        List<String> chunks = new TextChunker(76, 0).split(sixParagraphs());

        assertThat(chunks.stream().mapToInt(TextChunkerTest::words).sum()).isEqualTo(240);
    }

    @Test
    void sameInputGivesSameChunks() {
        assertThat(new TextChunker(76, 15).split(sixParagraphs()))
                .isEqualTo(new TextChunker(76, 15).split(sixParagraphs()));
    }

    @Test
    void aHeadingStaysWithTheTextThatFollowsIt() {
        String text = "a0 ".repeat(70) + "\n\n2. Next Section\n\nbody text follows here for the section.";

        List<String> chunks = new TextChunker(76, 0).split(text);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(1)).startsWith("2. Next Section\nbody text follows");
    }

    @Test
    void tableRowsStayOnOneLine() {
        StringBuilder table = new StringBuilder("NAME ROLE AGE\n");
        for (int i = 0; i < 80; i++) {
            table.append("Person").append(i).append(" Engineer ").append(20 + i).append('\n');
        }

        List<String> chunks = new TextChunker(76, 0).split(table.toString());

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks.stream().flatMap(chunk -> chunk.lines()).filter(line -> line.startsWith("Person")))
                .allMatch(line -> line.matches("Person\\d+ Engineer \\d+"));
    }

    @Test
    void aSingleVeryLongLineIsCutByWordsAndKeepsTheOverlap() {
        List<String> chunks = new TextChunker(100, 10).split("x" + " y".repeat(499));

        assertThat(chunks).hasSizeGreaterThan(4);
        assertThat(chunks).allSatisfy(chunk -> assertThat(words(chunk)).isLessThanOrEqualTo(100));
        assertThat(chunks.stream().mapToInt(TextChunkerTest::words).sum()).isGreaterThanOrEqualTo(500);
    }

    @Test
    void repairsHyphenationAndLigatures() {
        assertThat(new TextChunker(400, 0).split("The inter-\nnational \uFB01nal report"))
                .containsExactly("The international final report");
    }

    @Test
    void blankTextGivesNoChunks() {
        assertThat(new TextChunker(10, 0).split("  \n ")).isEmpty();
        assertThat(new TextChunker(10, 0).split(null)).isEmpty();
    }

    @Test
    void rejectsASizeOrOverlapThatMakesNoSense() {
        assertThatThrownBy(() -> new TextChunker(0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TextChunker(100, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TextChunker(100, 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("smaller than chunkSize");
    }

    @Test
    void adversarialWhitespaceFinishesQuickly() {
        String hostile = " ".repeat(200_000) + "-\n" + "a".repeat(200_000);

        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5), () -> new TextChunker(400, 50).split(hostile));
    }
}
