package com.my.tutipal_back.materials.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.repository.InMemoryRagSearchRepository;

/**
 * PT-86 sealed-v3 hybrid row ("hybrid-rrf", docs/PT-86_RAG_EVAL.md 14절). Harness only, not wired into Spring.
 * <ol>
 *   <li>Cosine list: the query session's cosine top 20 (same repository call as the tutor path), similarity >= 0.5
 *       kept (the tutor path's relevance filter).</li>
 *   <li>Gate: if that list is empty the result is empty - the tutor path's "no evidence -> general answer" signal.
 *       Because cosine top 3 is empty exactly when cosine top 20 is, no-answer behaviour equals the cosine row.</li>
 *   <li>BM25 list: char-bigram BM25 top 20 inside the same session (k1=1.2, b=0.75, score > 0), no cosine filter -
 *       the same lists the dev probe fused (2절).</li>
 *   <li>RRF(k=60) of the two lists; ties keep cosine order first. The caller takes the first 3 (sources max 3).</li>
 *   <li>Each returned hit carries its cosine similarity (RagHit contract), so BM25-only hits may be below 0.5.</li>
 * </ol>
 * min-candidates applies only to the rerank model call and has no role here.
 */
final class RagEvalHybrid implements RagEvalSearch.Searcher {

    static final String MODE = "hybrid-rrf";
    static final double MIN_SIMILARITY = 0.5;

    private final AiClient ai;
    private final InMemoryRagSearchRepository repo;
    private final String model;
    private final Map<Long, RagEvalBm25.Index> indexBySession = new HashMap<>();

    RagEvalHybrid(AiClient ai, InMemoryRagSearchRepository repo, String model, List<RagEvalMain.EvalChunk> chunks) {
        this.ai = ai;
        this.repo = repo;
        this.model = model;
        Map<Long, List<RagEvalMain.EvalChunk>> bySession = new HashMap<>();
        for (RagEvalMain.EvalChunk c : chunks) {
            bySession.computeIfAbsent(c.sessionId(), s -> new ArrayList<>()).add(c);
        }
        bySession.forEach((session, list) -> indexBySession.put(session, new RagEvalBm25.Index(list)));
    }

    /** Same entry conditions as RagSearchService.search; returns the whole fused list (callers cut to 3). */
    @Override
    public List<RagHit> search(Long sessionId, String query, int limit) {
        if (!repo.hasChunks(sessionId) || query == null || query.isBlank()) {
            return List.of();
        }
        String question = query.strip();
        String vector = AiClient.pgVector(ai.embedWithModel(List.of(question)).vectors().getFirst());
        List<RagHit> all = repo.findNearest(sessionId, model, vector, Integer.MAX_VALUE);   // session only
        List<RagHit> cosineTop = all.subList(0, Math.min(RagEvalBm25.TOP, all.size()));
        Map<String, Double> cosineByKey = new HashMap<>();
        all.forEach(h -> cosineByKey.put(RagEvalBm25.key(h), h.similarity()));
        RagEvalBm25.Index index = indexBySession.get(sessionId);
        List<RagHit> bm25 = index == null ? List.of() : index.top(question, RagEvalBm25.TOP);
        List<RagHit> fused = fuse(cosineTop, bm25, cosineByKey);
        return fused.subList(0, Math.min(Math.max(0, limit), fused.size()));
    }

    /**
     * The fusion rule on already-retrieved lists (pure, unit-tested): 0.5 filter on the cosine list, empty-gate,
     * RRF(k=60) with the BM25 list, cosine similarity attached to every hit.
     */
    static List<RagHit> fuse(List<RagHit> cosineTop, List<RagHit> bm25Top, Map<String, Double> cosineByKey) {
        List<RagHit> cosine = cosineTop.stream().filter(h -> h.similarity() >= MIN_SIMILARITY).toList();
        if (cosine.isEmpty()) {
            return List.of();
        }
        return RagEvalBm25.rrf(cosine, bm25Top, RagEvalBm25.RRF_K).stream()
                .map(h -> new RagHit(h.filename(), h.page(), h.content(),
                        cosineByKey.getOrDefault(RagEvalBm25.key(h), Double.NaN)))
                .toList();
    }
}
