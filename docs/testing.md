# Testing

Every change needs at least one test for the success path and one for a failure path (professor's baseline).

## Kinds of tests

| Name pattern | Runs in | Needs | Command |
|---|---|---|---|
| `*Test` | `mvn test` (surefire) | nothing | `make test` |
| `*IT` | `mvn verify` (failsafe) | Docker (Testcontainers) | `make it` |

CI runs both on every PR. Coverage (JaCoCo, unit plus integration) is in the job summary; there's no threshold.

## Building blocks (rag-test-support)

- `FakeEmbeddingModel`: deterministic word-hashing embedding. Texts that share words come out similar, texts that
  share none have similarity 0. Note that a similarity search with threshold 0 excludes chunks with no word in
  common with the query.
- `FakeChatModel`: returns a fixed answer or `respondWith(prompt -> ...)`, can `failWith(exception)`, and keeps
  every prompt for assertions (`lastPrompt()`). Each response carries token usage, by default the word counts of
  the prompt and the answer. `reportUsage(prompt, completion)` fixes the numbers, for testing a token cap.
  `reportNoUsage()` leaves usage out, and Spring AI then reports 0 tokens.
- `FakeModels`: `@Import` it to replace Ollama with both fakes in a Spring test.
- `PgvectorTestcontainer`: `@Import` it to get a pgvector Postgres wired as the DataSource. Flyway runs the
  migrations if the module has Flyway on its test classpath (retrieval-pre and rag-store do).

Services built on rag-store also declare the fake embedding factory:

```java
@TestConfiguration
static class Fakes {
    @Bean
    EmbeddingModelFactory fakeEmbeddings(RagStoreProperties properties) {
        return model -> new FakeEmbeddingModel(properties.dimensionsOf(model));
    }
}
```

## Patterns in this repo

- HTTP endpoint against a real database: `retrieval-pre/.../RetrievalControllerIT`, `ingest-static/.../DocumentControllerIT`.
- Calls to other services mocked with `MockRestServiceServer`: `rag-api/.../AskControllerTest`.
- LLM behaviour with the fake chat model: `retrieval-post/.../AnswerControllerTest`.
- A failing embedding model: `rag-store/.../ChunkWriterIT` replaces the factory with a `@Primary` one whose fake
  throws when a flag is set.
- Pure logic, no Spring: `eval/.../MetricsTest`, `rag-platform/.../StageTimerTest`.

Prefer plain unit tests for logic (normalization rules, filter parsing, RRF, stitching) and keep Spring tests for
wiring and HTTP behaviour. Use `MockMvcTester` with AssertJ for MVC tests.

## Not in CI

Real models. Answer quality is measured by the eval harness (`make eval`) against the running stack, and CI only
checks that the committed report is current. See `.claude/skills/eval-regression/SKILL.md`.

## Story 2 Task 4: negative tests for each control

Every control has a test with the control on. Tests never touch the internet: `UrlGuardTest` uses a fake resolver,
and `SafeFetcherTest` and `DynamicIngestionIT` use a local `HttpServer`. `SafeFetcherTest`'s guard lets loopback
through so the local server is reachable and keeps every other rule.

| Control | Test (in `ingest-dynamic/src/test/java/ro/iapc/rag/ingestdynamic`) |
|---|---|
| Loopback, private, link-local, metadata, CGNAT, multicast, IPv6 ULA and IPv4-in-IPv6 addresses | `UrlGuardTest.blocksLoopbackPrivateLinkLocalAndMetadataAddresses` (22 addresses), `allowsPublicAddresses` |
| An allowed name that resolves to a private address | `UrlGuardTest.refusesAnAllowedHostThatResolvesToAPrivateAddress`, `refusesTheWholeHostWhenOneOfItsAddressesIsBlocked` |
| The connection uses the checked addresses | `UrlGuardTest.returnsTheCheckedAddressesForTheConnection`, `SafeFetcherTest.refusesALoopbackAddressWhenNotExplicitlyLetThrough` (the server gets no request) |
| Domain allowlist, including IP literals and encoded loopback (`2130706433`, `0x7f.1`) | `UrlGuardTest.refusesUrlsOutsideTheRules`, `refusesToResolveAHostOffTheAllowlist` |
| HTTPS only | `UrlGuardTest.refusesUrlsOutsideTheRules`, `SafeFetcherTest.refusesAPlainHttpUrlWhenHttpsOnlyIsOn` |
| Redirects to blocked targets | `SafeFetcherTest.refusesARedirectToTheMetadataAddress`, `refusesARedirectToAnAllowedHostThatResolvesToTheMetadataAddress`, `refusesARedirectToAHostOffTheAllowlist`, `stopsAfterTooManyRedirects` |
| Timeout | `SafeFetcherTest.timesOutOnASlowServer` |
| Size limit, with and without `Content-Length` | `SafeFetcherTest.refusesABodyOverTheSizeLimitWithOrWithoutContentLength` |
| Content type | `SafeFetcherTest.refusesAContentTypeOffTheList` |
| Scripts and active content | `ContentSanitizerTest.stripsScriptsAndActiveContent`, `stripsActiveHtmlFromMarkdownAndKeepsTheText`, `handlesHostileMarkdownInLinearTime`, `DynamicIngestionIT.ingestsAPageARemotePdfAndRepoDocsAndCarriesOnPastAFailedSource` |
| Webhook payload with a blocked URL | `DynamicIngestionIT.aSignedEventForABlockedHostIs400` |
