package ro.iapc.rag.ingestdynamic;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Stable document ids for dynamic sources (docs/decisions.md): {@code web:<normalized URL>},
 * {@code repo:<owner>/<repo>/<path>} and {@code drop:<file name>} for the watched folder.
 */
public final class DocIds {

    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}");

    private DocIds() {}

    public static String web(URI url) {
        return "web:" + normalize(url);
    }

    public static String repo(String repo, String path) {
        return "repo:" + repo + "/" + path.replaceAll("^/+", "");
    }

    public static String drop(String fileName) {
        return "drop:" + fileName;
    }

    /** True for ids this service creates: {@code web:}, {@code repo:} or {@code drop:}. */
    public static boolean isDynamic(String docId) {
        return docId != null && (docId.startsWith("web:") || docId.startsWith("repo:") || docId.startsWith("drop:"));
    }

    /** Throws {@link IllegalArgumentException} unless {@code repo} looks like {@code owner/name}. */
    public static String checkRepo(String repo) {
        if (repo == null || !REPO.matcher(repo).matches() || repo.contains("..")) {
            throw new IllegalArgumentException("repo must look like owner/name, got: " + repo);
        }
        return repo;
    }

    /**
     * Lowercase scheme and host, no fragment, no default port, no trailing slash and query parameters sorted, so the
     * same page always gets the same id.
     */
    static String normalize(URI url) {
        String scheme = url.getScheme().toLowerCase(Locale.ROOT);
        String host = url.getHost().toLowerCase(Locale.ROOT);
        int port = url.getPort();
        boolean defaultPort =
                port == -1 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
        String path = url.getRawPath() == null ? "" : url.getRawPath().replaceAll("/+$", "");
        String query = url.getRawQuery() == null || url.getRawQuery().isEmpty()
                ? ""
                : "?"
                        + Arrays.stream(url.getRawQuery().split("&"))
                                .filter(p -> !p.isEmpty())
                                .sorted()
                                .collect(Collectors.joining("&"));
        return scheme + "://" + host + (defaultPort ? "" : ":" + port) + path + query;
    }
}
