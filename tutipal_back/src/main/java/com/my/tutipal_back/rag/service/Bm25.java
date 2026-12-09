package com.my.tutipal_back.rag.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Okapi BM25 over pre-tokenised documents, the same arithmetic as the eval harness (RagEvalBm25.Index on
 * feature/rag-wiki-corpus-v2, docs/PT-86_RAG_EVAL.md 34절 6항):
 * <ul>
 *   <li>k1 = 1.2, b = 0.75, idf = ln(1 + (N - n + 0.5) / (n + 0.5)), N = documents in the index;</li>
 *   <li>document terms counted with duplicates (tf), length = token count, avgdl = mean length;</li>
 *   <li>query terms deduplicated (first occurrence order), scores summed in that order;</li>
 *   <li>only score &gt; 0 is returned, descending; ties keep document order.</li>
 * </ul>
 * Built per search over one session's chunks with current tokens. Chunks without tokens are not in the index (they
 * only reach the results through the cosine candidates), so N is the tokenised subset.
 */
final class Bm25 {

    static final double K1 = 1.2;
    static final double B = 0.75;

    /** One indexed document: the chunk id and its tokens in document order. */
    record Doc(long id, List<String> tokens) {
    }

    /** A scored document. */
    record Scored(long id, double score) {
    }

    private final List<Long> ids = new ArrayList<>();
    private final List<Map<String, Integer>> tf = new ArrayList<>();
    private final List<Integer> length = new ArrayList<>();
    private final Map<String, Integer> df = new HashMap<>();
    private final double avg;

    Bm25(List<Doc> docs) {
        for (Doc doc : docs) {
            Map<String, Integer> counts = new HashMap<>();
            doc.tokens().forEach(term -> counts.merge(term, 1, Integer::sum));
            counts.keySet().forEach(term -> df.merge(term, 1, Integer::sum));
            ids.add(doc.id());
            tf.add(counts);
            length.add(doc.tokens().size());
        }
        avg = length.stream().mapToInt(Integer::intValue).average().orElse(1);
    }

    int size() {
        return ids.size();
    }

    /** Top {@code k} documents with score &gt; 0, descending; ties keep document order. */
    List<Scored> top(List<String> queryTerms, int k) {
        List<String> terms = List.copyOf(new LinkedHashSet<>(queryTerms));
        if (terms.isEmpty() || ids.isEmpty() || avg <= 0 || k <= 0) {
            return List.of();
        }
        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            double s = score(terms, i);
            if (s > 0) {
                scored.add(new Scored(ids.get(i), s));
            }
        }
        // List.sort is stable: equal scores keep document order
        scored.sort(Comparator.comparingDouble((Scored s) -> -s.score()));
        return List.copyOf(scored.subList(0, Math.min(k, scored.size())));
    }

    /** BM25 of document {@code index} for distinct query terms, summed in their order. */
    double score(List<String> distinctTerms, int index) {
        Map<String, Integer> counts = tf.get(index);
        double s = 0;
        for (String term : distinctTerms) {
            int f = counts.getOrDefault(term, 0);
            if (f == 0) {
                continue;
            }
            int n = df.getOrDefault(term, 0);
            double idf = Math.log(1 + (ids.size() - n + 0.5) / (n + 0.5));
            s += idf * f * (K1 + 1) / (f + K1 * (1 - B + B * length.get(index) / avg));
        }
        return s;
    }
}
