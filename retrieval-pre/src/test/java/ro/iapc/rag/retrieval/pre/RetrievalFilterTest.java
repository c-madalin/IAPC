package ro.iapc.rag.retrieval.pre;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.pgvector.PgVectorFilterExpressionConverter;

/** How {@link RetrievalService#filterFor} combines the client's filter with the latest-version default. */
class RetrievalFilterTest {

    private static final PgVectorFilterExpressionConverter SQL = new PgVectorFilterExpressionConverter();

    private static String sql(Map<String, List<String>> raw) {
        return SQL.convertExpression(RetrievalService.filterFor(raw));
    }

    @Test
    void noFilterSearchesTheLatestVersion() {
        assertThat(sql(null)).isEqualTo("metadata::jsonb @@ '$.\"is_latest\" == true'::jsonpath");
        assertThat(sql(Map.of())).isEqualTo("metadata::jsonb @@ '$.\"is_latest\" == true'::jsonpath");
    }

    @Test
    void anOrStaysInsideItsBracketsNextToTheLatestVersionCondition() {
        assertThat(sql(Map.of("page[lt]", List.of("2", "9"))))
                .isEqualTo(
                        "metadata::jsonb @@ '$.\"is_latest\" == true && ($.\"page\" < 2 || $.\"page\" < 9)'::jsonpath");
    }

    @Test
    void aVersionFilterReplacesTheLatestVersionCondition() {
        assertThat(sql(Map.of("version", List.of("0"), "doc_id", List.of("policy"))))
                .isEqualTo("metadata::jsonb @@ '$.\"doc_id\" == \"policy\" && $.\"version\" == \"0\"'::jsonpath");
    }

    @Test
    void anInvalidFilterIsRefused() {
        assertThatThrownBy(() -> RetrievalService.filterFor(Map.of("is_latest", List.of("false"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Valid fields");
    }
}
