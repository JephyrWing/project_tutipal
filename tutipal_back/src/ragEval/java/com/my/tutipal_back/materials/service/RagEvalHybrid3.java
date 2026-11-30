package com.my.tutipal_back.materials.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.RerankClient;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.repository.InMemoryRagSearchRepository;

/**
 * PT-86 sealed-v3 three-way hybrid rows (docs/PT-86_RAG_EVAL.md 18절). Harness only, not wired into Spring.
 * <ol>
 *   <li>Cosine top 20 with similarity >= 0.5, BM25 top 20 and graph top 20, all inside the query's session.</li>
 *   <li>Gate: empty when no cosine hit passes 0.5 (same empty condition as the cosine row and hybrid-rrf).</li>
 *   <li>RRF(k=60) over cosine, BM25, graph (ties: that list order). BM25 and graph hits are not cosine-filtered.</li>
 *   <li>"hybrid3-rrf-rerank-a": the first N=10 fused candidates go to the rerank model; fewer than 2 candidates or a
 *       rerank failure keeps the fused order (like the tutor path's min-candidates and cosine fallback).</li>
 * </ol>
 * Returned hits carry their cosine similarity.
 */
final class RagEvalHybrid3 implements RagEvalSearch.Searcher {

    static final String MODE = "hybrid3-rrf";
    static final String MODE_RERANK = "hybrid3-rrf-rerank-a";
    static final int RERANK_CANDIDATES = 10;
    static final int MIN_CANDIDATES = 2;
    private static final int MAX_QUERY_CHARS = 1000;      // same caps as RagSearchService
    private static final int MAX_DOCUMENT_CHARS = 2000;

    private final AiClient ai;
    private final InMemoryRagSearchRepository repo;
    private final String model;
    private final RerankClient reranker;   // null = no rerank
    private final Map<Long, RagEvalBm25.Index> bm25 = new HashMap<>();
    private final Map<Long, RagEvalGraph.Graph> graphs = new HashMap<>();
    int lastMatchedEntities;

    RagEvalHybrid3(AiClient ai, InMemoryRagSearchRepository repo, String model, List<RagEvalMain.EvalChunk> chunks,
                   Map<String, RagEvalGraph.Extraction> extractions, RerankClient reranker) {
        this.ai = ai;
        this.repo = repo;
        this.model = model;
        this.reranker = reranker;
        Map<Long, List<RagEvalMain.EvalChunk>> bySession = new HashMap<>();
        for (RagEvalMain.EvalChunk c : chunks) {
            bySession.computeIfAbsent(c.sessionId(), s -> new ArrayList<>()).add(c);
        }
        bySession.forEach((session, list) -> {
            bm25.put(session, new RagEvalBm25.Index(list));
            graphs.put(session, new RagEvalGraph.Graph(list, content -> extractions.get(RagEvalMain.sha256(content))));
        });
    }

    @Override
    public List<RagHit> search(Long sessionId, String query, int limit) {
        lastMatchedEntities = 0;
        if (!repo.hasChunks(sessionId) || query == null || query.isBlank()) {
            return List.of();
        }
        String question = query.strip();
        String vector = AiClient.pgVector(ai.embedWithModel(List.of(question)).vectors().getFirst());
        List<RagHit> all = repo.findNearest(sessionId, model, vector, Integer.MAX_VALUE);
        List<RagHit> cosineTop = all.subList(0, Math.min(RagEvalBm25.TOP, all.size()));
        Map<String, Double> cosineByKey = new HashMap<>();
        all.forEach(h -> cosineByKey.put(RagEvalBm25.key(h), h.similarity()));
        RagEvalBm25.Index index = bm25.get(sessionId);
        RagEvalGraph.Graph graph = graphs.get(sessionId);
        List<RagHit> keyword = index == null ? List.of() : index.top(question, RagEvalBm25.TOP);
        List<RagHit> graphHits = graph == null ? List.of() : graph.top(question, RagEvalGraph.TOP);
        lastMatchedEntities = graph == null ? 0 : graph.match(question).size();
        List<RagHit> fused = fuse(cosineTop, keyword, graphHits, cosineByKey);
        if (reranker != null) {
            fused = rerank(reranker, question, fused.subList(0, Math.min(RERANK_CANDIDATES, fused.size())));
        }
        return fused.subList(0, Math.min(Math.max(0, limit), fused.size()));
    }

    /** 0.5 filter on the cosine list, empty gate, RRF(k=60) of the three lists, cosine similarity on every hit. */
    static List<RagHit> fuse(List<RagHit> cosineTop, List<RagHit> bm25Top, List<RagHit> graphTop,
                             Map<String, Double> cosineByKey) {
        List<RagHit> cosine = cosineTop.stream().filter(h -> h.similarity() >= RagEvalHybrid.MIN_SIMILARITY).toList();
        if (cosine.isEmpty()) {
            return List.of();
        }
        return RagEvalBm25.rrf(List.of(cosine, bm25Top, graphTop), RagEvalBm25.RRF_K).stream()
                .map(h -> new RagHit(h.filename(), h.page(), h.content(),
                        cosineByKey.getOrDefault(RagEvalBm25.key(h), Double.NaN)))
                .toList();
    }

    /** Reorders the candidates by rerank score (stable on ties); keeps the fused order when skipped or failed. */
    static List<RagHit> rerank(RerankClient reranker, String question, List<RagHit> candidates) {
        if (candidates.size() < MIN_CANDIDATES) {
            return candidates;
        }
        double[] scores;
        try {
            scores = reranker.rerank(truncate(question, MAX_QUERY_CHARS),
                    candidates.stream().map(h -> truncate(h.content(), MAX_DOCUMENT_CHARS)).toList());
        } catch (RuntimeException e) {
            return candidates;
        }
        if (scores == null || scores.length != candidates.size()) {
            return candidates;
        }
        for (double s : scores) {
            if (!Double.isFinite(s)) {
                return candidates;
            }
        }
        return IntStream.range(0, candidates.size()).boxed()
                .sorted((x, y) -> Double.compare(scores[y], scores[x]))
                .map(candidates::get)
                .toList();
    }

    private static String truncate(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }
}
