package ro.iapc.rag.ingestdynamic;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeVisitor;

/**
 * Turns fetched HTML or Markdown into plain text for chunking. Story 2 Task 1 (boilerplate) and Task 4 (active
 * content).
 *
 * <p>HTML: drops scripts, styles, frames, embedded objects and forms, then page chrome (navigation, headers, footers,
 * sidebars, cookie and consent banners), keeps {@code main} or {@code article} when the page has one, and writes block
 * elements as paragraphs so {@code TextChunker} sees the structure. The output is text, so no markup, attribute or
 * {@code javascript:} link survives.
 *
 * <p>Markdown and plain text keep their text as is, minus raw HTML that could run when someone renders it: active
 * elements, {@code on*} handlers and {@code javascript:} links. Active elements and script links are removed by plain
 * scanning rather than regular expressions, which run in linear time and can't overflow the stack on hostile input.
 */
public final class ContentSanitizer {

    /** Cleaned text and the page title, if it had one. */
    public record Clean(String title, String text) {}

    private static final String ACTIVE_ELEMENTS =
            "script, style, noscript, template, iframe, frame, frameset, object, embed, applet, form, svg, canvas,"
                    + " link, meta, base, button, input, select, textarea";
    private static final String CHROME_ELEMENTS = "nav, header, footer, aside, [role=navigation], [role=banner],"
            + " [role=contentinfo], [role=complementary], [role=search], [aria-hidden=true], [hidden]";
    /** Class or id tokens of page chrome. Matched against single tokens, so "navigation-menu" and "cookie_bar" hit. */
    private static final Pattern CHROME_TOKEN = Pattern.compile("(?:^|[-_])(?:cookies?|consent|gdpr|banner|navbar|nav"
            + "|navbox|navigation|menu|breadcrumbs?|sidebar|footer|header|newsletter|subscribe|share|social|advert|ads"
            + "|promo|popup|modal|skip|editsection|noprint|toc)(?:$|[-_])");

    private static final String BLOCKS = "p, h1, h2, h3, h4, h5, h6, li, pre, blockquote, tr, dt, dd, figcaption,"
            + " caption, div, section, table, ul, ol, dl";

    /** Elements removed with everything inside them. */
    private static final List<String> ACTIVE_TAGS =
            List.of("script", "style", "iframe", "object", "embed", "applet", "form", "svg", "template", "noscript");
    /** Elements with no content worth keeping, removed as single tags. */
    private static final List<String> ACTIVE_VOID_TAGS = List.of("frame", "meta", "link", "base");

    private static final List<String> SCRIPT_SCHEMES = List.of("javascript:", "vbscript:", "data:");
    private static final Pattern TAG = Pattern.compile("<[a-zA-Z][^<>]{0,4096}>");
    private static final Pattern EVENT_HANDLER =
            Pattern.compile("(?i)\\s+on[a-z]{1,40}\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s>]+)");
    private static final Pattern SCRIPT_URL = Pattern.compile("(?i)(?:javascript|vbscript|data)\\s*:");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n{3,}");
    private static final Pattern SPACES = Pattern.compile("[ \\t\\u00A0]+");

    private ContentSanitizer() {}

    public static Clean html(String html, String baseUri) {
        Document doc = Jsoup.parse(html, baseUri);
        String title = doc.title().strip();
        doc.select(ACTIVE_ELEMENTS).remove();
        Element root = firstOf(doc, "main", "article", "[role=main]");
        if (root == null) {
            root = doc.body();
        }
        root.select(CHROME_ELEMENTS).remove();
        for (Element element : root.select("[class], [id]")) {
            if (element != root && isChrome(element)) {
                element.remove();
            }
        }
        return new Clean(title, tidy(text(root)));
    }

    public static String markdown(String text) {
        String clean = stripScriptLinks(stripActiveElements(text));
        Matcher tags = TAG.matcher(clean);
        StringBuilder out = new StringBuilder();
        while (tags.find()) {
            String tag = EVENT_HANDLER.matcher(tags.group()).replaceAll("");
            tag = SCRIPT_URL.matcher(tag).replaceAll("");
            tags.appendReplacement(out, Matcher.quoteReplacement(tag));
        }
        tags.appendTail(out);
        return tidy(out.toString());
    }

    /**
     * Removes active elements with their content, and stray opening or closing tags of them. Remembers where a closing
     * tag search failed, so many unclosed tags can't make it quadratic.
     */
    static String stripActiveElements(String s) {
        StringBuilder out = new StringBuilder(s.length());
        Map<String, Integer> noCloseFrom = new HashMap<>();
        int i = 0;
        while (i < s.length()) {
            int lt = s.indexOf('<', i);
            if (lt < 0) {
                out.append(s, i, s.length());
                break;
            }
            out.append(s, i, lt);
            boolean closing = lt + 1 < s.length() && s.charAt(lt + 1) == '/';
            String tag = tagAt(s, closing ? lt + 2 : lt + 1);
            if (tag == null) {
                out.append('<');
                i = lt + 1;
                continue;
            }
            int gt = s.indexOf('>', lt);
            if (gt < 0) {
                break;
            }
            i = gt + 1;
            if (closing || ACTIVE_VOID_TAGS.contains(tag) || s.charAt(gt - 1) == '/') {
                continue;
            }
            String end = "</" + tag;
            Integer failedFrom = noCloseFrom.get(tag);
            int close = failedFrom != null && failedFrom <= i ? -1 : indexOfIgnoreCase(s, end, i);
            if (close < 0) {
                noCloseFrom.merge(tag, i, Math::min);
                continue;
            }
            int closeGt = s.indexOf('>', close);
            i = closeGt < 0 ? s.length() : closeGt + 1;
        }
        return out.toString();
    }

    /** The active tag name starting at {@code from}, if the name ends there (not a prefix of a longer name). */
    private static String tagAt(String s, int from) {
        for (List<String> tags : List.of(ACTIVE_TAGS, ACTIVE_VOID_TAGS)) {
            for (String tag : tags) {
                int after = from + tag.length();
                if (s.regionMatches(true, from, tag, 0, tag.length())
                        && (after == s.length() || !Character.isLetterOrDigit(s.charAt(after)))) {
                    return tag;
                }
            }
        }
        return null;
    }

    private static int indexOfIgnoreCase(String s, String needle, int from) {
        for (int i = s.indexOf('<', from); i >= 0; i = s.indexOf('<', i + 1)) {
            if (s.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    /** Replaces the target of a Markdown link with a script scheme, {@code [x](javascript:...)}, by {@code #}. */
    static String stripScriptLinks(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            int open = s.indexOf("](", i);
            if (open < 0) {
                out.append(s, i, s.length());
                break;
            }
            int target = open + 2;
            while (target < s.length() && Character.isWhitespace(s.charAt(target))) {
                target++;
            }
            out.append(s, i, open + 2);
            if (!startsWithScriptScheme(s, target)) {
                i = open + 2;
                continue;
            }
            int depth = 1;
            int j = target;
            while (j < s.length() && depth > 0) {
                char c = s.charAt(j);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                } else if (c == '\n') {
                    break;
                }
                j++;
            }
            out.append("#)");
            i = j;
        }
        return out.toString();
    }

    private static boolean startsWithScriptScheme(String s, int from) {
        for (String scheme : SCRIPT_SCHEMES) {
            if (s.regionMatches(true, from, scheme, 0, scheme.length())) {
                return true;
            }
        }
        return false;
    }

    private static Element firstOf(Document doc, String... selectors) {
        for (String selector : selectors) {
            Element found = doc.selectFirst(selector);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean isChrome(Element element) {
        if (element.is("body, main, article")) {
            return false;
        }
        for (String token : element.classNames()) {
            if (CHROME_TOKEN.matcher(token.toLowerCase(Locale.ROOT)).find()) {
                return true;
            }
        }
        return CHROME_TOKEN.matcher(element.id().toLowerCase(Locale.ROOT)).find();
    }

    /** Text with a blank line around each block element and a line break for each {@code br}. */
    private static String text(Element root) {
        StringBuilder out = new StringBuilder();
        root.traverse(new NodeVisitor() {
            @Override
            public void head(Node node, int depth) {
                if (node instanceof TextNode text) {
                    boolean preformatted = node.parent() instanceof Element parent && parent.closest("pre") != null;
                    out.append(preformatted ? text.getWholeText() : text.text());
                } else if (node instanceof Element element) {
                    if (element.is("br")) {
                        out.append('\n');
                    } else if (element.is(BLOCKS)) {
                        out.append("\n\n");
                    } else if (element.is("td, th")) {
                        out.append(' ');
                    }
                }
            }

            @Override
            public void tail(Node node, int depth) {
                if (node instanceof Element element && element.is(BLOCKS)) {
                    out.append("\n\n");
                }
            }
        });
        return out.toString();
    }

    private static String tidy(String text) {
        String[] lines = text.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            out.append(SPACES.matcher(line).replaceAll(" ").strip()).append('\n');
        }
        return BLANK_LINES.matcher(out).replaceAll("\n\n").strip();
    }
}
