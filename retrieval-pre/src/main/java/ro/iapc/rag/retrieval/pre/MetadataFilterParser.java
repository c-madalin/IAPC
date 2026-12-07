package ro.iapc.rag.retrieval.pre;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op;
import ro.iapc.rag.common.MetadataKeys;

/**
 * Parses URL query parameters into a {@link MetadataFilter}. The syntax is {@code field=value} or
 * {@code field[op]=value}, for example {@code ?source=a.pdf&source=b.pdf&page[gte]=3}.
 *
 * <ul>
 *   <li>Several values under one parameter are OR: {@code source=a&source=b} matches either. For {@code ne} they mean
 *       "none of them", since an OR of inequalities would match everything.
 *   <li>Different parameters are AND, so {@code page[gte]=2&page[lte]=5} is a range.
 *   <li>{@code in} also takes a comma-separated list: {@code doc_id[in]=a,b}.
 * </ul>
 *
 * <p>Only the fields and operators in {@link #FIELDS} are accepted, and values are converted to the field's type before
 * they go into a {@code FilterExpressionBuilder}. Anything else is an {@link IllegalArgumentException}, which the API
 * turns into a 400 that lists the valid fields.
 */
public final class MetadataFilterParser {

    static final int MAX_PARAMETERS = 10;
    static final int MAX_VALUES = 20;
    static final int MAX_VALUE_LENGTH = 200;

    enum Operator {
        EQ,
        NE,
        GT,
        GTE,
        LT,
        LTE,
        IN;

        String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum Type {
        STRING,
        INTEGER
    }

    record Field(Type type, Set<Operator> operators) {}

    private static final Set<Operator> TEXT_OPERATORS = EnumSet.of(Operator.EQ, Operator.NE, Operator.IN);

    /** The whitelist. Keys are metadata keys as stored on every chunk. */
    static final Map<String, Field> FIELDS = Map.of(
            MetadataKeys.DOC_ID, new Field(Type.STRING, TEXT_OPERATORS),
            MetadataKeys.SOURCE, new Field(Type.STRING, TEXT_OPERATORS),
            MetadataKeys.VERSION, new Field(Type.STRING, EnumSet.of(Operator.EQ, Operator.IN)),
            MetadataKeys.PAGE, new Field(Type.INTEGER, EnumSet.allOf(Operator.class)));

    // Bounded quantifiers and no nesting, so a hostile parameter name can't make the match slow.
    private static final Pattern PARAMETER = Pattern.compile("([a-z_]{1,32})(?:\\[([a-z]{1,8})\\])?");

    private static final String VALID_FIELDS = FIELDS.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(e -> e.getKey() + " ("
                    + e.getValue().operators().stream().map(Operator::token).collect(Collectors.joining(", "))
                    + ")")
            .collect(Collectors.joining(", "));

    private MetadataFilterParser() {}

    /**
     * @return the parsed filter, or {@code null} when there are no parameters, so the caller uses its default search
     */
    public static MetadataFilter parse(Map<String, List<String>> rawFilters) {
        if (rawFilters == null || rawFilters.isEmpty()) {
            return null;
        }
        if (rawFilters.size() > MAX_PARAMETERS) {
            throw invalid("at most " + MAX_PARAMETERS + " filter parameters are allowed, got " + rawFilters.size());
        }
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        Op combined = null;
        boolean pinsVersion = false;
        // Sorted, so the same parameters always give the same expression whatever order the map has.
        for (Map.Entry<String, List<String>> entry : new TreeMap<>(rawFilters).entrySet()) {
            String parameter = entry.getKey() == null ? "" : entry.getKey();
            Matcher m = PARAMETER.matcher(parameter);
            if (!m.matches()) {
                throw invalid("'" + shorten(parameter) + "' is not a valid filter parameter");
            }
            String fieldName = m.group(1);
            Field field = FIELDS.get(fieldName);
            if (field == null) {
                throw invalid("unknown filter field '" + fieldName + "'");
            }
            Operator operator = operatorOf(m.group(2), parameter);
            if (!field.operators().contains(operator)) {
                throw invalid("operator '" + operator.token() + "' is not allowed on '" + fieldName + "'");
            }
            List<Object> values = values(parameter, operator, field.type(), entry.getValue());
            Op condition = condition(b, fieldName, operator, values);
            combined = combined == null ? condition : b.and(combined, condition);
            pinsVersion |= fieldName.equals(MetadataKeys.VERSION);
        }
        return new MetadataFilter(combined.build(), pinsVersion);
    }

    private static Operator operatorOf(String token, String parameter) {
        if (token == null) {
            return Operator.EQ;
        }
        for (Operator op : Operator.values()) {
            if (op.token().equals(token)) {
                return op;
            }
        }
        throw invalid("unknown operator '" + token + "' in '" + parameter + "'");
    }

    private static List<Object> values(String parameter, Operator operator, Type type, List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            throw invalid("'" + parameter + "' has no value");
        }
        List<String> strings = new ArrayList<>();
        for (String value : raw) {
            if (operator == Operator.IN && value != null) {
                strings.addAll(List.of(value.split(",", -1)));
            } else {
                strings.add(value);
            }
        }
        if (strings.size() > MAX_VALUES) {
            throw invalid("'" + parameter + "' takes at most " + MAX_VALUES + " values, got " + strings.size());
        }
        // LinkedHashMap keyed by the value drops duplicates and keeps the client's order.
        Map<Object, Boolean> converted = new LinkedHashMap<>();
        for (String value : strings) {
            if (value == null || value.isBlank()) {
                throw invalid("'" + parameter + "' has an empty value");
            }
            String stripped = value.strip();
            if (stripped.length() > MAX_VALUE_LENGTH) {
                throw invalid("a value of '" + parameter + "' is longer than " + MAX_VALUE_LENGTH + " characters");
            }
            converted.put(convert(parameter, type, stripped), Boolean.TRUE);
        }
        return List.copyOf(converted.keySet());
    }

    private static Object convert(String parameter, Type type, String value) {
        if (type == Type.STRING) {
            return value;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid("'" + parameter + "' needs a whole number, got '" + shorten(value) + "'");
        }
    }

    private static Op condition(FilterExpressionBuilder b, String field, Operator operator, List<Object> values) {
        if (values.size() == 1 && operator != Operator.IN) {
            return single(b, field, operator, values.getFirst());
        }
        return switch (operator) {
            case EQ, IN -> b.in(field, values);
            case NE -> b.nin(field, values);
            default -> {
                // The converter adds no brackets around OR, and && binds tighter than || in the JSON path.
                Op any = null;
                for (Object value : values) {
                    Op one = single(b, field, operator, value);
                    any = any == null ? one : b.or(any, one);
                }
                yield b.group(any);
            }
        };
    }

    private static Op single(FilterExpressionBuilder b, String field, Operator operator, Object value) {
        return switch (operator) {
            case EQ, IN -> b.eq(field, value);
            case NE -> b.ne(field, value);
            case GT -> b.gt(field, value);
            case GTE -> b.gte(field, value);
            case LT -> b.lt(field, value);
            case LTE -> b.lte(field, value);
        };
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid filter: " + reason + ". Valid fields: " + VALID_FIELDS
                + ". Syntax: field=value or field[op]=value");
    }

    private static String shorten(String s) {
        return s.length() <= 40 ? s : s.substring(0, 40) + "...";
    }
}
