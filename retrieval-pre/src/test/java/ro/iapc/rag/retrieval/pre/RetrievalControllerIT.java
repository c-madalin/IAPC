package ro.iapc.rag.retrieval.pre;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import ro.iapc.rag.common.MetadataKeys;
import ro.iapc.rag.store.EmbeddingModelFactory;
import ro.iapc.rag.store.RagStoreProperties;
import ro.iapc.rag.store.VectorStoreProvider;
import ro.iapc.rag.testsupport.FakeEmbeddingModel;
import ro.iapc.rag.testsupport.PgvectorTestcontainer;

@SpringBootTest(properties = "eureka.client.enabled=false")
@AutoConfigureMockMvc
@Import({PgvectorTestcontainer.class, RetrievalControllerIT.Fakes.class})
class RetrievalControllerIT {

    @TestConfiguration
    static class Fakes {
        @Bean
        EmbeddingModelFactory fakeEmbeddings(RagStoreProperties properties) {
            return model -> new FakeEmbeddingModel(properties.dimensionsOf(model));
        }
    }

    @Autowired
    MockMvcTester mvc;

    @Autowired
    VectorStoreProvider stores;

    @BeforeEach
    void seed() {
        stores.ensureActiveIndex();
        stores.active().delete("doc_id == 'policy'");
        stores.active()
                .add(List.of(
                        chunk(0, "policy: incident response escalation within one hour"),
                        chunk(1, "policy: passwords rotate every ninety days"),
                        chunk(2, "policy: backups are kept for one year"),
                        oldVersion(1, "policy: how often do passwords rotate per policy, every thirty days")));
    }

    @Test
    void retrievesClosestChunkFirst() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"  how often do passwords rotate per policy  \",\"topN\":2}"))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.chunks.length()").isEqualTo(2);
                    json.assertThat().extractingPath("$.chunks[0].chunkIndex").isEqualTo(1);
                    json.assertThat().extractingPath("$.chunks[0].similarity").isNotNull();
                    json.assertThat()
                            .extractingPath("$.normalizedQuery")
                            .isEqualTo("how often do passwords rotate per policy");
                });
    }

    @Test
    void searchesWithTheNormalizedQuery() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Hi, could you please tell me how often passwords rotate?\","
                                + "\"topN\":1}"))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.normalizedQuery").isEqualTo("how often passwords rotate");
                    json.assertThat().extractingPath("$.chunks[0].chunkIndex").isEqualTo(1);
                });
    }

    @Test
    void searchesWithTheAcronymAndItsFullForm() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Please, how often must IT rotate passwords?\",\"topN\":1}"))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.normalizedQuery")
                .isEqualTo("how often must IT rotate passwords (information technology)");
    }

    @Test
    void rejectsAQueryOverTheLengthLimit() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + "a".repeat(2001) + "\"}"))
                .hasStatus(400)
                .bodyJson()
                .extractingPath("$.detail")
                .asString()
                .contains("longer than 2000");
    }

    @Test
    void leavesOutChunksThatAreNotTheLatestVersion() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"how often do passwords rotate per policy\",\"topN\":10}"))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.chunks.length()").isEqualTo(3);
                    json.assertThat().extractingPath("$.chunks[*].version").isEqualTo(List.of("1", "1", "1"));
                });
    }

    @Test
    void rejectsBlankQuery() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\" \"}"))
                .hasStatus(400);
    }

    @Test
    void explicitVersionFilterReturnsTheOlderVersion() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"how often do passwords rotate\",\"topN\":10,"
                                + "\"rawFilters\":{\"version\":[\"0\"],\"doc_id\":[\"policy\"]}}"))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.chunks.length()").isEqualTo(1);
                    json.assertThat().extractingPath("$.chunks[0].version").isEqualTo("0");
                    json.assertThat()
                            .extractingPath("$.chunks[0].text")
                            .asString()
                            .contains("thirty days");
                });
    }

    @Test
    void twoValuesOfVersionSearchBothVersions() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"how often do passwords rotate per policy\",\"topN\":10,"
                                + "\"rawFilters\":{\"version\":[\"0\",\"1\"]}}"))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.chunks.length()")
                .isEqualTo(4);
    }

    @Test
    void combinesFieldsWithAndAndValuesWithOr() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"policy\",\"topN\":10,\"rawFilters\":{"
                                + "\"source\":[\"policy.pdf\",\"other.pdf\"],\"page[gte]\":[\"2\"]}}"))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat()
                            .extractingPath("$.chunks[*].page")
                            .asArray()
                            .containsExactlyInAnyOrder(2, 3);
                    json.assertThat().extractingPath("$.chunks[*].version").isEqualTo(List.of("1", "1"));
                });
    }

    @Test
    void anOrFilterStillLeavesOutOldVersions() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"how often do passwords rotate per policy\",\"topN\":10,"
                                + "\"rawFilters\":{\"page[lt]\":[\"2\",\"3\"]}}"))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.chunks[*].version").isEqualTo(List.of("1", "1"));
                    json.assertThat()
                            .extractingPath("$.chunks[*].page")
                            .asArray()
                            .containsExactlyInAnyOrder(1, 2);
                });
    }

    @Test
    void anUnknownFieldIs400AndListsTheValidFields() {
        assertThat(mvc.post()
                        .uri("/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"x\",\"rawFilters\":{\"is_latest\":[\"false\"]}}"))
                .hasStatus(400)
                .bodyJson()
                .extractingPath("$.detail")
                .asString()
                .contains("unknown filter field 'is_latest'")
                .contains("Valid fields: doc_id (eq, ne, in), page (eq, ne, gt, gte, lt, lte, in)");
    }

    @Test
    void returnsNeighborsInOrder() {
        assertThat(mvc.get().uri("/chunks/neighbors?docId=policy&version=1&index=1&window=1"))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.chunks[*].chunkIndex")
                .isEqualTo(List.of(0, 1, 2));
    }

    private static Document chunk(int index, String text) {
        return Document.builder()
                .text(text)
                .metadata(Map.of(
                        MetadataKeys.DOC_ID,
                        "policy",
                        MetadataKeys.VERSION,
                        "1",
                        MetadataKeys.SOURCE,
                        "policy.pdf",
                        MetadataKeys.PAGE,
                        index + 1,
                        MetadataKeys.CHUNK_INDEX,
                        index,
                        MetadataKeys.IS_LATEST,
                        true))
                .build();
    }

    private static Document oldVersion(int index, String text) {
        return Document.builder()
                .text(text)
                .metadata(Map.of(
                        MetadataKeys.DOC_ID,
                        "policy",
                        MetadataKeys.VERSION,
                        "0",
                        MetadataKeys.SOURCE,
                        "policy.pdf",
                        MetadataKeys.PAGE,
                        1,
                        MetadataKeys.CHUNK_INDEX,
                        index,
                        MetadataKeys.IS_LATEST,
                        false))
                .build();
    }
}
