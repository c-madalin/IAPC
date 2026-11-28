# Story 1 Task 1: manual check of 20 random chunks

Criterion: "A manual check of 20 random chunks shows no broken or garbled text."

## How to run it

```bash
make up
curl -X POST http://localhost:8080/ingest-static/documents/sync
bash scripts/sample-chunks.sh          # prints 20 random chunks; read each one
```

Look for: words cut in the middle, two columns mixed in one sentence, table rows merged into running text,
replacement characters (`\uFFFD`), ligature leftovers (`ﬁ`), repeated headers or footers.

## Result

Not done yet. Fill this in after running the script.

| Date | Chunk size / overlap | Chunks read | Problems found | Fix |
|---|---|---|---|---|
| | | 20 | | |
