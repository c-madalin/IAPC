package ro.iapc.rag.store;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Reads and writes {@code ingestion_manifest}. Both ingestion services write through it, so reconciliation (Story 1
 * Task 4) sees static and dynamic documents in one table.
 */
public class ManifestRepository {

    private static final RowMapper<ManifestEntry> ROW = (rs, i) -> new ManifestEntry(
            rs.getString("doc_id"),
            rs.getString("version"),
            rs.getString("source"),
            ManifestEntry.SourceType.fromColumn(rs.getString("source_type")),
            rs.getString("checksum"),
            rs.getString("embedding_model"),
            rs.getString("table_name"),
            rs.getInt("chunk_count"),
            rs.getObject("ingested_at", OffsetDateTime.class));

    private final JdbcTemplate jdbc;

    public ManifestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(ManifestEntry e) {
        jdbc.update(
                """
                insert into ingestion_manifest
                    (doc_id, version, source, source_type, checksum, embedding_model, table_name, chunk_count,
                     ingested_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, now())
                on conflict (doc_id, version, table_name) do update set
                    source = excluded.source, source_type = excluded.source_type, checksum = excluded.checksum,
                    embedding_model = excluded.embedding_model, chunk_count = excluded.chunk_count,
                    ingested_at = now()
                """,
                e.docId(),
                e.version(),
                e.source(),
                e.sourceType().column(),
                e.checksum(),
                e.embeddingModel(),
                e.tableName(),
                e.chunkCount());
    }

    /**
     * Writes the entry and, in the same statement, drops every other version of that document. For documents that
     * keep a single version (static ingestion), so an update leaves one manifest row, not one per version. Dynamic
     * ingestion keeps old versions and uses {@link #upsert}.
     */
    public void replace(ManifestEntry e) {
        jdbc.update(
                """
                with dropped as (
                    delete from ingestion_manifest where doc_id = ? and table_name = ? and version <> ?
                )
                insert into ingestion_manifest
                    (doc_id, version, source, source_type, checksum, embedding_model, table_name, chunk_count,
                     ingested_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, now())
                on conflict (doc_id, version, table_name) do update set
                    source = excluded.source, source_type = excluded.source_type, checksum = excluded.checksum,
                    embedding_model = excluded.embedding_model, chunk_count = excluded.chunk_count,
                    ingested_at = now()
                """,
                e.docId(),
                e.tableName(),
                e.version(),
                e.docId(),
                e.version(),
                e.source(),
                e.sourceType().column(),
                e.checksum(),
                e.embeddingModel(),
                e.tableName(),
                e.chunkCount());
    }

    public List<ManifestEntry> findAll() {
        return jdbc.query("select * from ingestion_manifest order by doc_id, version", ROW);
    }

    public Optional<ManifestEntry> findLatest(String docId, String tableName) {
        List<ManifestEntry> rows = jdbc.query(
                "select * from ingestion_manifest where doc_id = ? and table_name = ?"
                        + " order by ingested_at desc limit 1",
                ROW,
                docId,
                tableName);
        return rows.stream().findFirst();
    }

    public int deleteByDocId(String docId, String tableName) {
        return jdbc.update("delete from ingestion_manifest where doc_id = ? and table_name = ?", docId, tableName);
    }

    /**
     * @param orphanedVectors vectors with no manifest row, or staged vectors a write left behind
     * @param drift chunks that differ between manifest and store, summed per document, so a document with too many
     *     chunks cannot hide another with too few. Zero means they agree
     */
    public record Reconciliation(
            VectorIndex index,
            int manifestEntries,
            int manifestChunks,
            int actualChunks,
            int orphanedVectors,
            int drift) {}

    public Reconciliation reconcile(VectorIndex index, ChunkQueries chunks) {
        String table = index.tableName();
        int manifestEntries = count("select count(*) from ingestion_manifest where table_name = ?", table);
        int manifestChunks =
                count("select coalesce(sum(chunk_count), 0)::int from ingestion_manifest where table_name = ?", table);
        int actualChunks = count("select count(*) from " + table);
        int drift = count("""
                select coalesce(sum(abs(coalesce(m.chunks, 0) - coalesce(v.chunks, 0))), 0)::int
                from (select doc_id, sum(chunk_count) as chunks
                      from ingestion_manifest where table_name = ? group by doc_id) m
                full outer join (select metadata->>'doc_id' as doc_id, count(*) as chunks
                                 from %s group by 1) v on v.doc_id = m.doc_id
                """.formatted(table), table);
        return new Reconciliation(
                index, manifestEntries, manifestChunks, actualChunks, chunks.countOrphans(index), drift);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    public void copyForIndex(VectorIndex source, VectorIndex target) {
        for (ManifestEntry entry : findAll()) {
            if (source.tableName().equals(entry.tableName())) {
                upsert(new ManifestEntry(
                        entry.docId(),
                        entry.version(),
                        entry.source(),
                        entry.sourceType(),
                        entry.checksum(),
                        target.embeddingModel(),
                        target.tableName(),
                        entry.chunkCount(),
                        null));
            }
        }
    }
}
