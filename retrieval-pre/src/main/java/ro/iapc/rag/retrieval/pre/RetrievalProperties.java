package ro.iapc.rag.retrieval.pre;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param defaultTopN candidates returned when the request doesn't say
 * @param maxTopN upper bound on a requested topN
 * @param maxQueryLength longer queries are refused with a 400 before any rule runs
 * @param acronymsFile Spring resource location of the acronym dictionary
 */
@ConfigurationProperties("rag.retrieval")
public record RetrievalProperties(int defaultTopN, int maxTopN, int maxQueryLength, String acronymsFile) {

    public static final int DEFAULT_MAX_QUERY_LENGTH = 2000;

    public RetrievalProperties {
        if (defaultTopN <= 0) {
            defaultTopN = 20;
        }
        if (maxTopN <= 0) {
            maxTopN = 100;
        }
        if (maxQueryLength <= 0) {
            maxQueryLength = DEFAULT_MAX_QUERY_LENGTH;
        }
        if (acronymsFile == null || acronymsFile.isBlank()) {
            acronymsFile = "classpath:acronyms.yml";
        }
    }
}
