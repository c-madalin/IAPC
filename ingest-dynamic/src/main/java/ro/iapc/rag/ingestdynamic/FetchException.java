package ro.iapc.rag.ingestdynamic;

/**
 * A fetch that failed for a reason other than a security control: a network error, a timeout or a non-2xx status.
 *
 * @see BlockedUrlException for refusals, which are never retried
 */
public class FetchException extends RuntimeException {

    private final boolean retryable;

    public FetchException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    /** True for errors that may pass on a later try: I/O errors, timeouts, 5xx and 429. */
    public boolean retryable() {
        return retryable;
    }
}
