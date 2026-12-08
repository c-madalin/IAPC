package ro.iapc.rag.retrieval.pre;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Appends the full form of every acronym in a query (Story 3 Task 3), so the search sees both: "Is MFA mandatory"
 * becomes "Is MFA mandatory (Multi-Factor Authentication)". The dictionary is a YAML file with an {@code acronyms}
 * map, by default {@code classpath:acronyms.yml}.
 *
 * <p>Matching is case-sensitive, so "it" never matches "IT", and whole-word: the acronym can't have a letter, digit or
 * underscore on either side, except a plural "s". A query without acronyms comes back unchanged.
 */
public final class AcronymExpander {

    /** The most full forms one query gets, so a list of acronyms can't blow up the query. */
    static final int MAX_EXPANSIONS = 5;

    private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9&/.-]{0,14}[A-Za-z0-9])?");

    /** The result of one expansion: the query to search and the acronyms it expanded. */
    public record Expansion(String query, List<String> acronyms) {}

    private final Map<String, String> fullForms;
    private final Pattern pattern;

    AcronymExpander(Map<String, String> fullForms) {
        this.fullForms = Map.copyOf(fullForms);
        if (fullForms.isEmpty()) {
            this.pattern = null;
            return;
        }
        // Longest first, so CI/CD wins over a shorter key that starts the same way.
        String alternatives = fullForms.keySet().stream()
                .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
                .map(Pattern::quote)
                .collect(Collectors.joining("|"));
        this.pattern = Pattern.compile("(?<![\\p{L}\\p{N}_])(" + alternatives + ")s?(?![\\p{L}\\p{N}_])");
    }

    /**
     * Reads the dictionary. A missing or malformed file stops the service at startup with the reason, so a typo in an
     * edited file doesn't silently turn expansion off.
     */
    public static AcronymExpander load(Resource resource) {
        if (!resource.exists()) {
            throw new IllegalStateException("Acronym file not found: " + resource.getDescription());
        }
        Object root;
        try (InputStream in = resource.getInputStream()) {
            root = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException(
                    "Can't read acronym file " + resource.getDescription() + ": " + e.getMessage(), e);
        }
        return new AcronymExpander(parse(root, resource.getDescription()));
    }

    static Map<String, String> parse(Object root, String source) {
        if (!(root instanceof Map<?, ?> top) || !(top.get("acronyms") instanceof Map<?, ?> entries)) {
            throw new IllegalStateException(source + " needs a top-level 'acronyms' map");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            if (!(entry.getKey() instanceof String key)
                    || !VALID_KEY.matcher(key).matches()) {
                throw new IllegalStateException(source + ": '" + entry.getKey()
                        + "' is not a valid acronym. Use letters, digits and & / . - inside, and quote keys"
                        + " that YAML reads as booleans or numbers");
            }
            if (!(entry.getValue() instanceof String full) || full.isBlank()) {
                throw new IllegalStateException(source + ": acronym " + key + " needs a full form as text");
            }
            result.put(key, full.strip());
        }
        return result;
    }

    public int size() {
        return fullForms.size();
    }

    public Expansion expand(String query) {
        if (pattern == null) {
            return new Expansion(query, List.of());
        }
        Set<String> found = new LinkedHashSet<>();
        Matcher m = pattern.matcher(query);
        while (m.find()) {
            found.add(m.group(1));
        }
        if (found.isEmpty()) {
            return new Expansion(query, List.of());
        }
        String lowerQuery = query.toLowerCase(Locale.ROOT);
        List<String> expanded = new ArrayList<>();
        List<String> forms = new ArrayList<>();
        for (String acronym : found) {
            String full = fullForms.get(acronym);
            if (forms.size() == MAX_EXPANSIONS) {
                break;
            }
            if (!lowerQuery.contains(full.toLowerCase(Locale.ROOT))) {
                expanded.add(acronym);
                forms.add(full);
            }
        }
        if (forms.isEmpty()) {
            return new Expansion(query, List.of());
        }
        return new Expansion(query + " (" + String.join("; ", forms) + ")", List.copyOf(expanded));
    }
}
