# retrieval-pre: Story 3, pre-retrieval

retrieval-pre (port 8084) turns a question and its URL filters into the 20 closest chunks. Before the vector
search, it runs three steps in this order:

1. It parses the filters (Task 3.1).
2. It normalizes the query (Task 3.2).
3. It expands acronyms (Task 3.3).

Task 3.4, the multi-query expander, is not implemented yet.

## Task 3.1: metadata filters

`MetadataFilterParser` reads the URL parameters as `field=value` or `field[op]=value` and builds a Spring AI
filter expression. It never turns request text into a filter string.

| Field | Type | Operators |
|---|---|---|
| `doc_id` | text | `eq`, `ne`, `in` |
| `source` | text | `eq`, `ne`, `in` |
| `version` | text | `eq`, `in` |
| `page` | whole number | `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in` |

Several values under one key are OR, and different keys are AND:

```
POST /api/ask?source=a.pdf&source=b.pdf&page[gte]=3&page[lte]=5
```

An unknown field, an operator the field doesn't allow, or a bad value gets a 400 that lists the valid fields. A
request may have at most 10 keys, 20 values per key and 200 characters per value. Every search also gets
`is_latest == true`, unless it filters on `version`. A request without filters runs the normal search.

`docs/postman/iapc-filters.postman_collection.json` has an example request for each case.

## Task 3.2: query normalization

`QueryNormalizer` runs five precompiled regex rules from its `RULES` list, in this order:

1. Unicode NFKC.
2. Replace invisible and control characters with a space.
3. Collapse whitespace.
4. Strip polite openings ("Hi, could you please tell me").
5. Strip a trailing `?` or `!` and polite closings ("thanks").

Each rule gives the same result when run twice. The rules keep the case, because acronym matching needs it. If
the rules would leave nothing, the service searches the query as sent. Queries over 2000 characters get a 400.

The normalizer is safe against ReDoS. No pattern nests quantifiers, and the phrase rules only look at the start of
the query and its last 40 characters. `QueryNormalizerTest` gives each of 13 adversarial 2000-character inputs
100 ms, and it checks a table of normal cases. Each search writes one INFO log line with the original query and
the normalized one.

## Task 3.3: acronym expansion

`AcronymExpander` reads `src/main/resources/acronyms.yml` at startup. The file has 38 acronyms taken from the PDFs
in `resources/`. It appends the full form of each acronym it finds:

```
Is MFA mandatory  ->  Is MFA mandatory (Multi-Factor Authentication)
```

Matching is case-sensitive and whole-word, so "it" never matches `IT`. A plural `s` also matches (`APIs`). A
query gets at most 5 full forms, and a full form already in the query is skipped. A query with no acronyms passes
through unchanged. A malformed file stops the service at startup.

To use another dictionary, set `ACRONYMS_FILE`, for example `ACRONYMS_FILE=file:/app/config/acronyms.yml`.
Compose mounts the file into the container, so you can edit it without rebuilding the image.

## Settings

| Env var | Default | Meaning |
|---|---|---|
| `RETRIEVAL_TOP_N` | `20` | Candidates returned to retrieval-post |
| `RETRIEVAL_MAX_QUERY_LENGTH` | `2000` | Longer queries get a 400 |
| `ACRONYMS_FILE` | `classpath:acronyms.yml` | Acronym dictionary |

## Tests

```
./mvnw -pl retrieval-pre -am test     # MetadataFilterParserTest, QueryNormalizerTest, AcronymExpanderTest
make it                               # RetrievalControllerIT, against Postgres in Testcontainers
```

Golden questions q15 to q19 in `eval/data/golden-set.json` use acronyms and polite phrasing. The reasons behind
each choice are in `docs/decisions.md` (2026-12-07, Story 3).
