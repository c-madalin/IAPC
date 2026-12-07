package ro.iapc.rag.retrieval.pre;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.vectorstore.pgvector.PgVectorFilterExpressionConverter;

class MetadataFilterParserTest {

    private static final PgVectorFilterExpressionConverter SQL = new PgVectorFilterExpressionConverter();

    /** The JSON path the vector store gets, without the SQL around it. */
    private static String jsonPath(Map<String, List<String>> raw) {
        String sql = SQL.convertExpression(MetadataFilterParser.parse(raw).expression());
        return sql.substring("metadata::jsonb @@ '".length(), sql.length() - "'::jsonpath".length());
    }

    static List<Arguments> validFilters() {
        return List.of(
                Arguments.of(Map.of("source", List.of("a.pdf")), "$.\"source\" == \"a.pdf\""),
                Arguments.of(
                        Map.of("source", List.of("a.pdf", "b.pdf")),
                        "($.\"source\" == \"a.pdf\" || $.\"source\" == \"b.pdf\")"),
                Arguments.of(Map.of("doc_id[in]", List.of("a,b")), "($.\"doc_id\" == \"a\" || $.\"doc_id\" == \"b\")"),
                Arguments.of(Map.of("source[ne]", List.of("a.pdf")), "$.\"source\" != \"a.pdf\""),
                Arguments.of(
                        Map.of("source[ne]", List.of("a.pdf", "b.pdf")),
                        "!($.\"source\" == \"a.pdf\" || $.\"source\" == \"b.pdf\")"),
                Arguments.of(Map.of("page[gte]", List.of("3")), "$.\"page\" >= 3"),
                Arguments.of(
                        Map.of("page[gte]", List.of("2"), "page[lte]", List.of("5")),
                        "$.\"page\" >= 2 && $.\"page\" <= 5"),
                Arguments.of(Map.of("page[lt]", List.of("2", "9")), "$.\"page\" < 2 || $.\"page\" < 9"),
                Arguments.of(Map.of("page", List.of(" 4 ")), "$.\"page\" == 4"),
                Arguments.of(Map.of("source", List.of("a.pdf", "a.pdf")), "$.\"source\" == \"a.pdf\""),
                Arguments.of(
                        Map.of("source", List.of("a.pdf"), "page[gt]", List.of("1")),
                        "$.\"page\" > 1 && $.\"source\" == \"a.pdf\""),
                Arguments.of(
                        Map.of("source", List.of("a.pdf", "b.pdf"), "page[gt]", List.of("1")),
                        "$.\"page\" > 1 && ($.\"source\" == \"a.pdf\" || $.\"source\" == \"b.pdf\")"));
    }

    @ParameterizedTest
    @MethodSource("validFilters")
    void buildsTheExpectedJsonPath(Map<String, List<String>> raw, String expected) {
        assertThat(jsonPath(raw)).isEqualTo(expected);
    }

    @Test
    void noParametersMeansNoFilter() {
        assertThat(MetadataFilterParser.parse(null)).isNull();
        assertThat(MetadataFilterParser.parse(Map.of())).isNull();
    }

    @Test
    void marksAFilterOnVersion() {
        assertThat(MetadataFilterParser.parse(Map.of("version", List.of("2"))).pinsVersion())
                .isTrue();
        assertThat(MetadataFilterParser.parse(Map.of("source", List.of("a.pdf")))
                        .pinsVersion())
                .isFalse();
    }

    @Test
    void quotesInValuesStayInsideTheJsonString() {
        assertThat(jsonPath(Map.of("source", List.of("x\" || $.\"is_latest\" == false || \"' OR 1=1 --"))))
                .isEqualTo("$.\"source\" == \"x\\\" || $.\\\"is_latest\\\" == false || \\\"'' OR 1=1 --\"");
    }

    static List<Arguments> invalidFilters() {
        Map<String, List<String>> tooManyParameters = new LinkedHashMap<>();
        IntStream.range(0, MetadataFilterParser.MAX_PARAMETERS + 1)
                .forEach(i -> tooManyParameters.put("page[gt]" + "x".repeat(i), List.of("1")));
        return List.of(
                Arguments.of(Map.of("is_latest", List.of("false")), "unknown filter field 'is_latest'"),
                Arguments.of(Map.of("checksum", List.of("abc")), "unknown filter field 'checksum'"),
                Arguments.of(Map.of("source[like]", List.of("a")), "unknown operator 'like'"),
                Arguments.of(Map.of("source[gt]", List.of("a")), "operator 'gt' is not allowed on 'source'"),
                Arguments.of(Map.of("version[ne]", List.of("1")), "operator 'ne' is not allowed on 'version'"),
                Arguments.of(Map.of("page", List.of("three")), "needs a whole number"),
                Arguments.of(Map.of("page[gte]", List.of("1.5")), "needs a whole number"),
                Arguments.of(Map.of("source", List.of(" ")), "has an empty value"),
                Arguments.of(Map.of("doc_id[in]", List.of("a,,b")), "has an empty value"),
                Arguments.of(Map.of("source", List.of()), "has no value"),
                Arguments.of(Map.of("source", List.of("x".repeat(201))), "longer than 200"),
                Arguments.of(
                        Map.of("doc_id[in]", List.of(String.join(",", java.util.Collections.nCopies(21, "a")))),
                        "at most 20 values"),
                Arguments.of(Map.of("Source", List.of("a")), "not a valid filter parameter"),
                Arguments.of(Map.of("source[eq", List.of("a")), "not a valid filter parameter"),
                Arguments.of(Map.of("metadata->>'source'", List.of("a")), "not a valid filter parameter"),
                Arguments.of(tooManyParameters, "at most 10 filter parameters"));
    }

    @ParameterizedTest
    @MethodSource("invalidFilters")
    void rejectsAndListsTheValidFields(Map<String, List<String>> raw, String reason) {
        assertThatThrownBy(() -> MetadataFilterParser.parse(raw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(reason)
                .hasMessageContaining("Valid fields: doc_id (eq, ne, in), page (eq, ne, gt, gte, lt, lte, in), "
                        + "source (eq, ne, in), version (eq, in)");
    }
}
