package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import ro.iapc.rag.ingestdynamic.DynamicIngestionService.Result;
import ro.iapc.rag.ingestdynamic.DynamicIngestionService.Status;
import tools.jackson.databind.json.JsonMapper;

/** The parts of the service that need no store or fetcher. DynamicIngestionIT covers the rest against pgvector. */
class DynamicIngestionServiceTest {

    private final DynamicIngestionService service = new DynamicIngestionService(
            null, null, null, null, null, TestProperties.defaults().build(), new SimpleMeterRegistry());

    @Test
    void aNullSourceIsReportedAsFailedAndTheBatchCarriesOn() {
        List<Result> results = service.ingestAll(Arrays.asList(null, new SourceSpec(null, "bad", null, null)));

        assertThat(results).extracting(Result::status).containsExactly(Status.FAILED, Status.FAILED);
        assertThat(results.getFirst().error()).contains("null");
    }

    @Test
    void aFailedResultKeepsItsCauseOutOfTheJson() {
        String json = JsonMapper.builder()
                .build()
                .writeValueAsString(Result.failed("x", null, new IllegalStateException("boom")));

        assertThat(json).contains("\"error\":\"boom\"").doesNotContain("cause", "stackTrace");
    }

    @Test
    void refusesToDeleteADocumentThatIngestStaticOwns() {
        assertThatThrownBy(() -> service.delete("static:handbook.pdf"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only dynamic documents");
    }

    @Test
    void aQueuedJobThrowsTheRetryableFailureOfARepoBatch() {
        SourceSpec repo = new SourceSpec(null, "acme/handbook", null, null);
        FetchException unavailable = new FetchException("answered 503", null, true);
        DynamicIngestionService spied = spy(service);
        doReturn(List.of(
                        new Result("a.md", "repo:acme/handbook/docs/a.md", "1", Status.INGESTED, 3),
                        Result.failed("b.md", "repo:acme/handbook/docs/b.md", new IllegalArgumentException("bad")),
                        Result.failed("c.md", "repo:acme/handbook/docs/c.md", unavailable)))
                .when(spied)
                .ingest(repo);

        assertThatThrownBy(() -> spied.ingestOrThrow(repo)).isSameAs(unavailable);
    }

    @Test
    void aQueuedJobReturnsTheResultsWhenNothingFailed() {
        SourceSpec repo = new SourceSpec(null, "acme/handbook", null, null);
        List<Result> ok = List.of(new Result("a.md", "repo:acme/handbook/docs/a.md", "1", Status.INGESTED, 3));
        DynamicIngestionService spied = spy(service);
        doReturn(ok).when(spied).ingest(repo);

        assertThat(spied.ingestOrThrow(repo)).isEqualTo(ok);
    }

    @Test
    void blankSourceFieldsCountAsAbsent() {
        SourceSpec spec = new SourceSpec("  ", "acme/handbook", "", " ");
        spec.validate();

        assertThat(spec.url()).isNull();
        assertThat(spec.describe()).isEqualTo("repo:acme/handbook@main/docs");
        assertThatThrownBy(() -> new SourceSpec("", " ", null, null).validate())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
