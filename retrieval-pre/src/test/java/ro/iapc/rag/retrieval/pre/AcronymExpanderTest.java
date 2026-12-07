package ro.iapc.rag.retrieval.pre;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;

class AcronymExpanderTest {

    private static final AcronymExpander EXPANDER = new AcronymExpander(Map.of(
            "MFA", "multi-factor authentication",
            "IT", "information technology",
            "CI/CD", "continuous integration and continuous delivery",
            "CI", "configuration item",
            "API", "application programming interface",
            "SSO", "single sign-on"));

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            Is MFA mandatory|Is MFA mandatory (multi-factor authentication)
            Does SSO need MFA|Does SSO need MFA (single sign-on; multi-factor authentication)
            MFA or MFA|MFA or MFA (multi-factor authentication)
            Who runs the CI/CD pipeline|Who runs the CI/CD pipeline (continuous integration and continuous delivery)
            Which CI is affected|Which CI is affected (configuration item)
            Which APIs are public|Which APIs are public (application programming interface)
            Is MFA (multi-factor authentication) required|Is MFA (multi-factor authentication) required
            Who handles IT tickets|Who handles IT tickets (information technology)
            MFA-enabled accounts|MFA-enabled accounts (multi-factor authentication)
            """)
    void appendsTheFullForm(String query, String expected) {
        assertThat(EXPANDER.expand(query).query()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            Is it mandatory
            Is mfa mandatory
            MFAS are in use
            the SMFA team
            ITEM numbers
            Where is SSO2
            PAPI tokens
            What is the password policy
            """)
    void leavesQueriesWithoutAWholeWordAcronymAlone(String query) {
        AcronymExpander.Expansion result = EXPANDER.expand(query);
        assertThat(result.query()).isEqualTo(query);
        assertThat(result.acronyms()).isEmpty();
    }

    @Test
    void reportsWhichAcronymsItExpanded() {
        assertThat(EXPANDER.expand("Does SSO need MFA").acronyms()).containsExactly("SSO", "MFA");
    }

    @Test
    void capsTheNumberOfFullForms() {
        Map<String, String> many = new LinkedHashMap<>();
        for (char c = 'A'; c <= 'H'; c++) {
            many.put("X" + c, "full " + c);
        }
        AcronymExpander expander = new AcronymExpander(many);
        assertThat(expander.expand("XA XB XC XD XE XF XG XH").acronyms()).hasSize(AcronymExpander.MAX_EXPANSIONS);
    }

    @Test
    void anEmptyDictionaryPassesEverythingThrough() {
        assertThat(new AcronymExpander(Map.of()).expand("Is MFA mandatory").query())
                .isEqualTo("Is MFA mandatory");
    }

    @Test
    void theShippedDictionaryLoadsAndExpands() {
        AcronymExpander shipped = AcronymExpander.load(new ClassPathResource("acronyms.yml"));
        assertThat(shipped.size()).isGreaterThan(30);
        assertThat(shipped.expand("Is MFA mandatory").query())
                .isEqualTo("Is MFA mandatory (Multi-Factor Authentication)");
    }

    @Test
    void anExternalFileReplacesTheDictionary(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("acronyms.yml");
        Files.writeString(file, "acronyms:\n  ZTA: zero trust architecture\n", StandardCharsets.UTF_8);
        AcronymExpander custom = AcronymExpander.load(new FileSystemResource(file));
        assertThat(custom.expand("Do we use ZTA").query()).isEqualTo("Do we use ZTA (zero trust architecture)");
        assertThat(custom.expand("Is MFA mandatory").query()).isEqualTo("Is MFA mandatory");
    }

    @Test
    void aMissingFileStopsStartup(@TempDir Path dir) {
        assertThatThrownBy(() -> AcronymExpander.load(new FileSystemResource(dir.resolve("nope.yml"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not found");
    }

    @Test
    void malformedFilesAreRefusedWithTheReason() {
        assertThatThrownBy(() -> load("acronyms: [MFA]"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("top-level 'acronyms' map");
        assertThatThrownBy(() -> load("acronyms:\n  NO: Norway\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("quote keys");
        assertThatThrownBy(() -> load("acronyms:\n  MFA: \n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("needs a full form");
        assertThatThrownBy(() -> load("acronyms:\n  \"M F A\": x\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a valid acronym");
        assertThatThrownBy(() -> load("acronyms: {MFA: x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Can't read acronym file");
    }

    private static AcronymExpander load(String yaml) {
        return AcronymExpander.load(new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8), "test yaml"));
    }
}
