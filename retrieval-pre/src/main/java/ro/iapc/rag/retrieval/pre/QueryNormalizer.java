package ro.iapc.rag.retrieval.pre;

import java.text.Normalizer;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cleans a question before it is embedded (Story 3 Task 2). The rules run once, in the order of {@link #RULES}, and
 * each one is idempotent, so normalizing twice gives the same result as normalizing once.
 *
 * <p>All patterns are compiled once. None nests a quantifier inside another, and the two that strip phrases only look
 * at a fixed position (the start, or the last {@value #TAIL} characters), so the time is linear in the query length.
 * The case is kept, because acronym expansion (Task 3) matches upper-case acronyms.
 */
public final class QueryNormalizer {

    /** One named step. The name shows up in tests and in the order list of the docs. */
    record Rule(String name, UnaryOperator<String> apply) {}

    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /**
     * One polite opening phrase at the start of the text, with the comma or colon after it. Stripped repeatedly, so
     * "Hi, could you please tell me" goes in three steps.
     */
    private static final Pattern POLITE_PREFIX = Pattern.compile(
            "(?:hi|hello|hey|greetings|good (?:morning|afternoon|evening)"
                    + "|please|pls|kindly"
                    + "|(?:can|could|would|will) you (?:please )?(?:tell me|show me|let me know|explain to me"
                    + "|help me understand|explain)"
                    + "|i(?:'d| would) like to know|i want to know|i was wondering|i wonder|do you know"
                    + "|tell me|quick question)"
                    + "(?: (?:if|whether))?\\b[ ,:;!.]*",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** A polite closing word at the very end, after any punctuation is gone. */
    private static final Pattern POLITE_SUFFIX = Pattern.compile(
            "[ ,]*\\b(?:please|thanks|thank you(?: very much)?|thx)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** {@link #POLITE_SUFFIX} only sees this many characters at the end. Longer than its longest match. */
    static final int TAIL = 40;

    static final List<Rule> RULES = List.of(
            new Rule("unicode_nfkc", s -> Normalizer.normalize(s, Normalizer.Form.NFKC)),
            new Rule("invisible_characters", s -> INVISIBLE.matcher(s).replaceAll(" ")),
            new Rule(
                    "collapse_whitespace",
                    s -> WHITESPACE.matcher(s).replaceAll(" ").strip()),
            new Rule("polite_prefix", QueryNormalizer::stripPolitePrefix),
            new Rule("trailing_punctuation_and_politeness", QueryNormalizer::stripEnding));

    private QueryNormalizer() {}

    /**
     * @return the normalized query, or the stripped original if the rules would leave nothing (for example "please?")
     */
    public static String normalize(String query) {
        String result = query;
        for (Rule rule : RULES) {
            result = rule.apply().apply(result);
        }
        return result.isEmpty() ? query.strip() : result;
    }

    private static String stripPolitePrefix(String s) {
        Matcher m = POLITE_PREFIX.matcher(s);
        // Each round removes at least one character, so this ends.
        while (!s.isEmpty() && m.reset(s).lookingAt() && m.end() > 0) {
            s = s.substring(m.end());
        }
        return s;
    }

    private static String stripEnding(String s) {
        String before;
        do {
            before = s;
            int end = s.length();
            while (end > 0 && isTrailingNoise(s.charAt(end - 1))) {
                end--;
            }
            s = s.substring(0, end);
            int tailStart = Math.max(0, s.length() - TAIL);
            // Transparent bounds, so \b at the start of the region still sees the character before it.
            Matcher m = POLITE_SUFFIX.matcher(s).region(tailStart, s.length()).useTransparentBounds(true);
            if (m.find()) {
                s = s.substring(0, m.start());
            }
        } while (!s.equals(before));
        return s;
    }

    private static boolean isTrailingNoise(char c) {
        return c == '?' || c == '!' || c == ' ' || c == ',';
    }
}
