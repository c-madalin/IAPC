package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import org.junit.jupiter.api.Test;

class DocIdsTest {

    @Test
    void normalizesEquivalentUrlsToOneId() {
        String expected = "web:https://docs.example.org/guide?a=1&b=2";
        assertThat(DocIds.web(URI.create("HTTPS://Docs.Example.org:443/guide/?b=2&a=1#intro")))
                .isEqualTo(expected);
        assertThat(DocIds.web(URI.create("https://docs.example.org/guide?a=1&b=2")))
                .isEqualTo(expected);
    }

    @Test
    void keepsANonDefaultPortAndDropsAnEmptyQuery() {
        assertThat(DocIds.web(URI.create("http://site.test:8089/?"))).isEqualTo("web:http://site.test:8089");
    }

    @Test
    void buildsRepoAndDropIds() {
        assertThat(DocIds.repo("ossf/scorecard", "/docs/faq.md")).isEqualTo("repo:ossf/scorecard/docs/faq.md");
        assertThat(DocIds.drop("notes.md")).isEqualTo("drop:notes.md");
    }

    @Test
    void rejectsMalformedRepoNames() {
        assertThatThrownBy(() -> DocIds.checkRepo("ossf")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DocIds.checkRepo("../etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DocIds.checkRepo("a/b/c")).isInstanceOf(IllegalArgumentException.class);
    }
}
