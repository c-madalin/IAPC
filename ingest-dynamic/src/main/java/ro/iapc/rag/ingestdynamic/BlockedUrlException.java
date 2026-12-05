package ro.iapc.rag.ingestdynamic;

/**
 * A URL, redirect or response that the SSRF and content controls refuse. Extends {@link IllegalArgumentException},
 * so an HTTP request that names such a URL gets a 400 from {@code ApiExceptionHandler}.
 */
public class BlockedUrlException extends IllegalArgumentException {

    public BlockedUrlException(String message) {
        super(message);
    }
}
