package ro.iapc.rag.retrieval.pre;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class QueryNormalizerTest {

    /** Proposed limit for one adversarial query; see docs/open-items.md. */
    static final Duration REDOS_LIMIT = Duration.ofMillis(100);

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', ignoreLeadingAndTrailingWhitespace = false, textBlock = """
            Is MFA mandatory?|Is MFA mandatory
            Please, is MFA mandatory?|is MFA mandatory
            please tell me the minimum password length??|the minimum password length
            Could you please tell me how long passwords must be?|how long passwords must be
            Can you tell me who owns incident response?|who owns incident response
            Would you explain the update cycle?|the update cycle
            Hi, could you tell me what GDPR requires?|what GDPR requires
            Hello! What is the backup retention period?|What is the backup retention period
            Good morning, who approves access requests?|who approves access requests
            I'd like to know the idle session timeout.|the idle session timeout.
            I would like to know who the handbook applies to?!|who the handbook applies to
            Do you know if laptops must be encrypted?|laptops must be encrypted
            I was wondering whether VPN is required|VPN is required
            Kindly list the NIST functions, thanks!|list the NIST functions
            What is the password policy, please?|What is the password policy
            What is the password policy? Thank you very much!|What is the password policy
            "  How   often\\tare\\n backups tested ?  "|How often are backups tested
            Is SSO used?​|Is SSO used
            Ｗhat is ＭＦＡ？|What is MFA
            pleased to ask: what is a hiring policy?|pleased to ask: what is a hiring policy
            Highlights of the policy?|Highlights of the policy
            please?|please?
            ???|???
            """)
    void normalizes(String query, String expected) {
        assertThat(QueryNormalizer.normalize(query.translateEscapes())).isEqualTo(expected);
    }

    static List<String> samples() {
        List<String> fragments = List.of(
                "Hi, ",
                "please ",
                "Please, ",
                "could you tell me ",
                "do you know if ",
                "thanks",
                " please",
                "?",
                "!",
                "  ",
                "\t",
                "MFA ",
                "what is ",
                "the policy",
                ",",
                "I'd like to know ",
                "Thank you",
                "hey");
        Random random = new Random(42);
        List<String> samples = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            StringBuilder sb = new StringBuilder();
            int parts = 1 + random.nextInt(6);
            for (int j = 0; j < parts; j++) {
                sb.append(fragments.get(random.nextInt(fragments.size())));
            }
            samples.add(sb.toString());
        }
        return samples;
    }

    @ParameterizedTest
    @MethodSource("samples")
    void normalizingTwiceChangesNothing(String query) {
        String once = QueryNormalizer.normalize(query);
        assertThat(QueryNormalizer.normalize(once)).isEqualTo(once);
    }

    @ParameterizedTest
    @MethodSource("samples")
    void everyRuleIsIdempotentOnItsOwn(String query) {
        for (QueryNormalizer.Rule rule : QueryNormalizer.RULES) {
            String once = rule.apply().apply(query);
            assertThat(rule.apply().apply(once)).as(rule.name()).isEqualTo(once);
        }
    }

    @Test
    void rulesRunInTheDocumentedOrder() {
        assertThat(QueryNormalizer.RULES.stream().map(QueryNormalizer.Rule::name))
                .containsExactly(
                        "unicode_nfkc",
                        "invisible_characters",
                        "collapse_whitespace",
                        "polite_prefix",
                        "trailing_punctuation_and_politeness");
    }

    static List<String> adversarial() {
        int n = RetrievalProperties.DEFAULT_MAX_QUERY_LENGTH;
        return List.of(
                "please ".repeat(n / 7),
                "could you please tell me ".repeat(n / 25),
                "hi, ".repeat(n / 4),
                "?".repeat(n),
                "!? ".repeat(n / 3),
                ",".repeat(n),
                " ".repeat(n - 1) + "x",
                "\t\n".repeat(n / 2),
                "a".repeat(n - 1) + "?",
                "thanks ".repeat(n / 7),
                "x" + " please".repeat(n / 7 - 1),
                "​".repeat(n),
                "do you know if ".repeat(n / 15) + "?".repeat(30));
    }

    @ParameterizedTest
    @MethodSource("adversarial")
    void adversarialInputFinishesInTime(String query) {
        QueryNormalizer.normalize("warm up the JIT, please?");
        assertTimeoutPreemptively(REDOS_LIMIT, () -> QueryNormalizer.normalize(query));
    }
}
