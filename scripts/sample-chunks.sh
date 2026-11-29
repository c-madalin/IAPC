#!/usr/bin/env bash
# Prints random published chunks so you can read them for broken or garbled text (Story 1 Task 1).
# Needs the stack running (make up) and the sample set synced (POST /ingest-static/documents/sync).
#   bash scripts/sample-chunks.sh                 # 20 chunks from the default index
#   TABLE=vector_store_mxbai_embed_large COUNT=5 bash scripts/sample-chunks.sh
set -euo pipefail

TABLE="${TABLE:-vector_store_nomic_embed_text}"
COUNT="${COUNT:-20}"

docker compose exec -T pgvector psql -U rag -d rag -v ON_ERROR_STOP=1 -x -c \
  "select metadata->>'source' as source, metadata->>'page' as page, metadata->>'chunk_index' as chunk_index, content
   from ${TABLE}
   where metadata->>'staged_version' is null
   order by random()
   limit ${COUNT};"
