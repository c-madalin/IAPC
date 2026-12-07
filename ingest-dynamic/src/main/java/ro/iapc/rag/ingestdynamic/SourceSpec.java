package ro.iapc.rag.ingestdynamic;

/**
 * One source in {@code POST /sources} or a webhook payload: either {@code url} (a page or a remote file) or
 * {@code repo} (GitHub {@code owner/name}) with an optional {@code ref} (default {@code main}) and {@code path}
 * (default {@code docs}).
 */
public record SourceSpec(String url, String repo, String ref, String path) {

    /** Blank fields become null, so every caller can test for presence with {@code != null}. */
    public SourceSpec {
        url = blankToNull(url);
        repo = blankToNull(repo);
        ref = blankToNull(ref);
        path = blankToNull(path);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    public static SourceSpec ofUrl(String url) {
        return new SourceSpec(url, null, null, null);
    }

    /** Throws {@link IllegalArgumentException} unless exactly one of {@code url} and {@code repo} is set. */
    public void validate() {
        boolean hasUrl = url != null && !url.isBlank();
        boolean hasRepo = repo != null && !repo.isBlank();
        if (hasUrl == hasRepo) {
            throw new IllegalArgumentException("a source needs exactly one of url or repo");
        }
        if (hasRepo) {
            DocIds.checkRepo(repo);
            if (refOrDefault().contains("..") || pathOrDefault().contains("..")) {
                throw new IllegalArgumentException("ref and path must not contain '..'");
            }
        }
    }

    public String refOrDefault() {
        return ref == null || ref.isBlank() ? "main" : ref.strip();
    }

    public String pathOrDefault() {
        return path == null || path.isBlank() ? "docs" : path.strip();
    }

    /** Key for logs and job de-duplication. */
    public String describe() {
        return url != null && !url.isBlank()
                ? url.strip()
                : "repo:" + repo + "@" + refOrDefault() + "/" + pathOrDefault();
    }
}
