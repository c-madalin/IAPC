package ro.iapc.rag.ingest;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Splits plain text into chunks of at most {@code chunkSize} words, where each chunk starts with the last
 * {@code chunkOverlap} words of the one before it. Pure Java, no PDF or Spring types, so it is unit-tested alone.
 *
 * <p>Structure-aware: paragraphs (blank-line separated) and headings are kept together as long as they fit. A heading
 * stays with the text that follows it. A block that is too big is split at line breaks first, so table rows stay
 * whole, and only a single line that is still too big is split by words.
 *
 * <p>Sizes are counted in whitespace-separated words, the unit documented for {@code CHUNK_SIZE} and
 * {@code CHUNK_OVERLAP}. That needs no tokenizer and keeps chunks well inside an embedding model's context window.
 */
public final class TextChunker {

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");
    private static final Pattern HYPHEN_AT_LINE_END = Pattern.compile("(\\p{L})-\\n(\\p{Ll})");
    private static final Pattern INLINE_SPACE = Pattern.compile("[ \\t\\u00A0]+");
    private static final Pattern NUMBERED_HEADING =
            Pattern.compile("^\\d{1,2}(?:\\.\\d{1,2})+\\.?\\s+\\p{Lu}.*|^\\d{1,2}\\.\\s+\\p{Lu}.*");
    private static final String PARAGRAPH_BREAK = "\n\n";
    private static final String LINE_BREAK = "\n";
    private static final int MAX_HEADING_LENGTH = 80;
    private static final int MAX_HEADING_WORDS = 12;

    private final int maxWords;
    private final int overlapWords;
    /** New words per chunk when one line has to be cut: a full chunk minus the words carried over. */
    private final int sliceWords;

    /**
     * @param chunkSize maximum words per chunk, positive
     * @param chunkOverlap words repeated at the start of the next chunk; 0 or more and smaller than chunkSize
     */
    public TextChunker(int chunkSize, int chunkOverlap) {
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive, got " + chunkSize);
        }
        if (chunkOverlap < 0 || chunkOverlap >= chunkSize) {
            throw new IllegalArgumentException("chunkOverlap must be at least 0 and smaller than chunkSize ("
                    + chunkSize + "), got " + chunkOverlap);
        }
        this.maxWords = chunkSize;
        this.overlapWords = chunkOverlap;
        this.sliceWords = chunkSize - chunkOverlap;
    }

    /** Returns the chunks in reading order. Blank input gives an empty list. */
    public List<String> split(String text) {
        List<Segment> segments = new ArrayList<>();
        for (String block : blocks(text)) {
            if (countWords(block) <= maxWords) {
                segments.add(new Segment(block, PARAGRAPH_BREAK));
                continue;
            }
            String separator = PARAGRAPH_BREAK;
            for (String line : block.split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                if (countWords(line) <= maxWords) {
                    segments.add(new Segment(line, separator));
                } else {
                    boolean firstSlice = true;
                    for (String slice : wordSlices(line)) {
                        segments.add(new Segment(slice, firstSlice ? separator : " "));
                        firstSlice = false;
                    }
                }
                separator = LINE_BREAK;
            }
        }
        return pack(segments);
    }

    /** Fills chunks greedily with segments. A new chunk starts with the tail of the previous one, if there is room. */
    private List<String> pack(List<Segment> segments) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentWords = 0;
        for (Segment segment : segments) {
            int words = countWords(segment.text());
            if (currentWords > 0 && currentWords + words > maxWords) {
                String done = current.toString().strip();
                chunks.add(done);
                String carry = tail(done, Math.max(0, Math.min(overlapWords, maxWords - words)));
                current.setLength(0);
                current.append(carry);
                currentWords = countWords(carry);
            }
            if (current.length() > 0) {
                current.append(segment.separator());
            }
            current.append(segment.text());
            currentWords += words;
        }
        if (currentWords > 0) {
            chunks.add(current.toString().strip());
        }
        return chunks;
    }

    /** Cleans the text and groups its lines into blocks: paragraphs, with each heading attached to what follows. */
    static List<String> blocks(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        // NFKC turns ligatures (fi, fl) and non-breaking spaces into plain characters.
        String clean = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replace("\r\n", "\n")
                .replace('\r', '\n');
        clean = CONTROL.matcher(clean).replaceAll(" ");
        clean = HYPHEN_AT_LINE_END.matcher(clean).replaceAll("$1$2");

        List<String> blocks = new ArrayList<>();
        StringBuilder block = new StringBuilder();
        boolean headingOnly = false;
        for (String raw : clean.split("\n", -1)) {
            String line = INLINE_SPACE.matcher(raw).replaceAll(" ").strip();
            if (line.isEmpty()) {
                if (!headingOnly) {
                    flush(blocks, block);
                }
                continue;
            }
            if (isHeading(line)) {
                flush(blocks, block);
                block.append(line);
                headingOnly = true;
                continue;
            }
            if (block.length() > 0) {
                block.append('\n');
            }
            block.append(line);
            headingOnly = false;
        }
        flush(blocks, block);
        return blocks;
    }

    private static void flush(List<String> blocks, StringBuilder block) {
        if (block.length() > 0) {
            blocks.add(block.toString());
            block.setLength(0);
        }
    }

    /** A short numbered line ("1.2 Scope") or a short all-caps line. Table rows like "1 Alice 30" don't match. */
    static boolean isHeading(String line) {
        if (line.length() > MAX_HEADING_LENGTH || countWords(line) > MAX_HEADING_WORDS) {
            return false;
        }
        boolean numbered = NUMBERED_HEADING.matcher(line).matches();
        char last = line.charAt(line.length() - 1);
        if (last == ',' || last == ';' || (last == '.' && !numbered)) {
            return false;
        }
        if (numbered) {
            return true;
        }
        long letters = line.chars().filter(Character::isLetter).count();
        return letters >= 3 && line.equals(line.toUpperCase(Locale.ROOT));
    }

    private List<String> wordSlices(String line) {
        String[] words = line.split(" ");
        List<String> slices = new ArrayList<>();
        for (int i = 0; i < words.length; i += sliceWords) {
            slices.add(String.join(" ", Arrays.copyOfRange(words, i, Math.min(words.length, i + sliceWords))));
        }
        return slices;
    }

    static int countWords(String text) {
        int count = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            boolean space = Character.isWhitespace(text.charAt(i));
            if (!space && !inWord) {
                count++;
            }
            inWord = !space;
        }
        return count;
    }

    /** The last {@code words} words of the text, with their original spacing. */
    static String tail(String text, int words) {
        if (words <= 0) {
            return "";
        }
        int count = 0;
        int i = text.length();
        while (i > 0) {
            while (i > 0 && Character.isWhitespace(text.charAt(i - 1))) {
                i--;
            }
            if (i == 0) {
                break;
            }
            while (i > 0 && !Character.isWhitespace(text.charAt(i - 1))) {
                i--;
            }
            if (++count == words) {
                break;
            }
        }
        return text.substring(i).strip();
    }

    /** A piece of text and what goes in front of it when it follows other text in the same chunk. */
    private record Segment(String text, String separator) {}
}
