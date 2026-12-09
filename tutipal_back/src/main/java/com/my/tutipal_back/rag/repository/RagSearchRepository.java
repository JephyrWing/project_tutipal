package com.my.tutipal_back.rag.repository;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.rag.dto.RagHit;

@Repository
public class RagSearchRepository {

    /**
     * Visibility shared by every search read (findNearest, findTokens, findByIds): same session on both tables,
     * indexed material, original present, not hidden. Deleted materials take their chunks with them (ON DELETE CASCADE).
     */
    private static final String VISIBLE = """
            m.session_id = ? AND c.session_id = m.session_id
                AND m.indexed_at IS NOT NULL AND NOT m.original_missing AND m.hidden_at IS NULL
            """;

    /** BM25 document of one chunk: its id and stored tokens (document order, duplicates kept). */
    public record ChunkTokens(long id, List<String> tokens) {
        public ChunkTokens {
            tokens = List.copyOf(tokens);
        }
    }

    /**
     * Identity of a session's BM25 document set (the rows {@link #findTokens} would return): the row count and the md5
     * of {@code "id:tokenizer"} for every such chunk in id order. Hiding, restoring, deleting, re-indexing or
     * (re)tokenizing chunks changes it: chunk ids are never reused and a chunk's text never changes under its id.
     * Unlike count/max/sum of ids, two different id sets ({1,4,5} vs {2,3,5}) cannot share it in practice.
     */
    public record TokenFingerprint(long count, String digest) {
    }

    /** A chunk waiting for tokens (no tokens, or tokens of another tokenizer version). */
    public record ChunkText(long id, String content) {
    }

    private final JdbcTemplate jdbc;

    public RagSearchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean hasChunks(Long sessionId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                """
                SELECT EXISTS (SELECT 1 FROM materials
                    WHERE session_id = ? AND indexed_at IS NOT NULL AND NOT original_missing AND hidden_at IS NULL)
                """,
                Boolean.class, sessionId));
    }

    public List<RagHit> findNearest(Long sessionId, String embeddingModel, String vector, int limit) {
        return jdbc.query("""
                SELECT m.filename, c.page, c.content, 1 - (c.embedding <=> ?::vector) AS sim
                FROM material_chunks c JOIN materials m ON m.id = c.material_id
                WHERE m.session_id = ? AND c.session_id = m.session_id
                    AND m.indexed_at IS NOT NULL AND NOT m.original_missing AND m.hidden_at IS NULL
                    AND c.embedding_model = ?
                ORDER BY c.embedding <=> ?::vector LIMIT ?""",
                (rs, i) -> new RagHit(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3), rs.getDouble(4)),
                vector, sessionId, embeddingModel, vector, limit);
    }

    /**
     * BM25 documents of a session: visible chunks of the same embedding model whose tokens were made by
     * {@code tokenizer} (stale versions and chunks without tokens are left out), in chunk id order.
     * Reads ids and tokens only, never chunk text.
     */
    public List<ChunkTokens> findTokens(Long sessionId, String embeddingModel, String tokenizer) {
        return jdbc.query("SELECT c.id, c.bm25_tokens FROM material_chunks c JOIN materials m ON m.id = c.material_id"
                        + " WHERE " + VISIBLE + " AND c.embedding_model = ? AND c.bm25_tokenizer = ? ORDER BY c.id",
                (rs, i) -> new ChunkTokens(rs.getLong(1), strings(rs.getArray(2))),
                sessionId, embeddingModel, tokenizer);
    }

    /**
     * {@link TokenFingerprint} of the rows {@link #findTokens} would return, under the same filters. Cost: one pass
     * over the session's visible chunk ids and versions (no token arrays, no text), O(n) in the session's chunk count,
     * against loading every token array of the session for each question without the cache.
     */
    public TokenFingerprint tokenFingerprint(Long sessionId, String embeddingModel, String tokenizer) {
        return jdbc.queryForObject("SELECT count(*), coalesce(md5(string_agg(c.id::text || ':' || c.bm25_tokenizer,"
                        + " ',' ORDER BY c.id)), '')"
                        + " FROM material_chunks c JOIN materials m ON m.id = c.material_id"
                        + " WHERE " + VISIBLE + " AND c.embedding_model = ? AND c.bm25_tokenizer = ?",
                (rs, i) -> new TokenFingerprint(rs.getLong(1), rs.getString(2)),
                sessionId, embeddingModel, tokenizer);
    }

    /**
     * The given chunks as hits with their cosine similarity to {@code vector}, in the order of {@code ids}, under the
     * same visibility and embedding-model filter as {@link #findNearest} (ids that no longer qualify are dropped).
     */
    public List<RagHit> findByIds(Long sessionId, String embeddingModel, String vector, List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, RagHit> byId = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    SELECT c.id, m.filename, c.page, c.content, 1 - (c.embedding <=> ?::vector) AS sim
                    FROM material_chunks c JOIN materials m ON m.id = c.material_id
                    WHERE""" + " " + VISIBLE + " AND c.embedding_model = ? AND c.id = ANY (?)");
            ps.setString(1, vector);
            ps.setLong(2, sessionId);
            ps.setString(3, embeddingModel);
            ps.setArray(4, con.createArrayOf("bigint", ids.toArray()));
            return ps;
        }, rs -> {
            byId.put(rs.getLong(1),
                    new RagHit(rs.getString(2), (Integer) rs.getObject(3), rs.getString(4), rs.getDouble(5)));
        });
        return ids.stream().map(byId::get).filter(hit -> hit != null).toList();
    }

    /**
     * Backfill work: chunks of visible materials without tokens, or (when {@code currentTokenizer} is known) with
     * tokens of another version. Oldest first.
     */
    public List<ChunkText> findChunksNeedingTokens(String currentTokenizer, int limit) {
        String stale = currentTokenizer == null ? "c.bm25_tokenizer IS NULL"
                : "(c.bm25_tokenizer IS NULL OR c.bm25_tokenizer <> ?)";
        String sql = "SELECT c.id, c.content FROM material_chunks c JOIN materials m ON m.id = c.material_id"
                + " WHERE " + stale + " AND c.session_id = m.session_id AND m.indexed_at IS NOT NULL"
                + " AND NOT m.original_missing AND m.hidden_at IS NULL ORDER BY c.id LIMIT ?";
        Object[] args = currentTokenizer == null ? new Object[] {limit} : new Object[] {currentTokenizer, limit};
        return jdbc.query(sql, (rs, i) -> new ChunkText(rs.getLong(1), rs.getString(2)), args);
    }

    /** Chunks of one material that have no tokens yet (right after indexing), in chunk id order. */
    public List<ChunkText> findUntokenizedChunks(Long materialId) {
        return jdbc.query("SELECT id, content FROM material_chunks WHERE material_id = ? AND bm25_tokenizer IS NULL"
                + " ORDER BY id", (rs, i) -> new ChunkText(rs.getLong(1), rs.getString(2)), materialId);
    }

    /**
     * Stores tokens per chunk id with their tokenizer version. A chunk deleted meanwhile (re-indexing replaces rows)
     * simply updates nothing. Returns the number of rows written.
     */
    public int updateTokens(List<ChunkTokens> rows, String tokenizer) {
        if (rows.isEmpty()) {
            return 0;
        }
        int[] counts = jdbc.batchUpdate(
                "UPDATE material_chunks SET bm25_tokens = ?, bm25_tokenizer = ? WHERE id = ?",
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        ChunkTokens row = rows.get(i);
                        ps.setArray(1, ps.getConnection().createArrayOf("text", row.tokens().toArray()));
                        ps.setString(2, tokenizer);
                        ps.setLong(3, row.id());
                    }

                    @Override
                    public int getBatchSize() {
                        return rows.size();
                    }
                });
        return Arrays.stream(counts).map(c -> Math.max(0, c)).sum();
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object[] values = (Object[]) array.getArray();
        List<String> out = new ArrayList<>(values.length);
        for (Object value : values) {
            if (value != null) {
                out.add(value.toString());
            }
        }
        return out;
    }
}
