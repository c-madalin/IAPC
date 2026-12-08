package ro.iapc.rag.retrieval.post;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import ro.iapc.rag.retrieval.post.rerank.Reranker;
import ro.iapc.rag.testsupport.FakeChatModel;
import ro.iapc.rag.testsupport.FakeModels;

@SpringBootTest(properties = "eureka.client.enabled=false")
@AutoConfigureMockMvc
@Import({FakeModels.class, AnswerControllerTest.FakeReranker.class})
class AnswerControllerTest {

    /** Ranks later chunks higher, so a test can see that the reranked order reaches the prompt. */
    @TestConfiguration
    static class FakeReranker {
        @Bean
        @Primary
        Reranker reverseReranker() {
            return (query, texts) -> {
                double[] scores = new double[texts.size()];
                for (int i = 0; i < scores.length; i++) {
                    scores[i] = (i + 1.0) / scores.length;
                }
                return scores;
            };
        }
    }

    @Autowired
    ConfigurableApplicationContext context;

    private static final String ONE_CHUNK = """
            {"query":"How often do passwords rotate?","chunks":[
              {"id":"1","docId":"policy","version":"1","source":"policy.pdf","page":3,"chunkIndex":4,
               "text":"Passwords rotate every 90 days.","score":0.31,"similarity":0.82}]}
            """;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    FakeChatModel chatModel;

    @Test
    void answersWithCitationsAndSendsHeadersToTheModel() {
        chatModel.respondWith(prompt -> "Every 90 days [source: policy.pdf, version: 1, page: 3]");

        assertThat(mvc.post()
                        .uri("/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ONE_CHUNK))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.refused").isEqualTo(false);
                    json.assertThat().extractingPath("$.citations[0].source").isEqualTo("policy.pdf");
                    json.assertThat().extractingPath("$.topSimilarity").isEqualTo(0.82);
                });
        assertThat(chatModel.lastPrompt().getContents()).contains("CONTEXT [source: policy.pdf, version: 1, page: 3]");
    }

    @Test
    void theRerankedOrderReachesThePromptAndTheResponse() {
        chatModel.respondWith(prompt -> "Every 90 days [source: second.pdf, version: 1, page: 1]");

        assertThat(mvc.post()
                        .uri("/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"q","chunks":[
                                  {"id":"1","docId":"first","version":"1","source":"first.pdf","page":1,
                                   "chunkIndex":0,"text":"first text","score":0.9,"similarity":0.9},
                                  {"id":"2","docId":"second","version":"1","source":"second.pdf","page":1,
                                   "chunkIndex":0,"text":"second text","score":0.8,"similarity":0.8}]}
                                """))
                .hasStatusOk()
                .bodyJson()
                .satisfies(json -> {
                    json.assertThat().extractingPath("$.rankedChunks[0].id").isEqualTo("2");
                    json.assertThat().extractingPath("$.rankedChunks[0].score").isEqualTo(1.0);
                    json.assertThat()
                            .extractingPath("$.rankedChunks[0].similarity")
                            .isEqualTo(0.8);
                });
        assertThat(chatModel.lastPrompt().getContents()).containsSubsequence("second text", "first text");
    }

    @Test
    void theRealModelIsNotLoadedInTests() {
        assertThat(context.getBeanFactory().containsSingleton("crossEncoderReranker"))
                .isFalse();
    }

    @Test
    void topSimilarityIsNullWhenNoChunkHasASimilarity() {
        chatModel.respondWith(prompt -> "Every 90 days [source: policy.pdf, version: 1, page: 3]");

        assertThat(mvc.post()
                        .uri("/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ONE_CHUNK.replace(",\"similarity\":0.82", "")))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.topSimilarity")
                .isNull();
    }

    @Test
    void refusesWithoutCallingTheModelWhenThereAreNoChunks() {
        int before = chatModel.prompts().size();

        assertThat(mvc.post()
                        .uri("/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"q\",\"chunks\":[]}"))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.refused")
                .isEqualTo(true);
        assertThat(chatModel.prompts()).hasSize(before);
    }

    @Test
    void modelFailureIsA500() {
        chatModel.failWith(new IllegalStateException("ollama down"));

        assertThat(mvc.post()
                        .uri("/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ONE_CHUNK))
                .hasStatus(500);
    }
}
