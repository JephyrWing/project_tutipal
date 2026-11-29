package com.my.tutipal_back.materials.service;

import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.repository.InMemoryRagSearchRepository;

/**
 * Offline dev-only probe (spec 11, follow-up card material): char-bigram BM25 (k1=1.2, b=0.75) inside the query's
 * session, and RRF(k=60) of BM25 top-20 with cosine top-20 (similarity >= 0.5). Not wired into Spring.
 */
final class RagEvalBm25 {

    static final double K1 = 1.2;
    static final double B = 0.75;
    static final int TOP = 20;
    static final int RRF_K = 60;

    private RagEvalBm25() {
    }

    static List<String> bigrams(String text) {
        String t = text.toLowerCase().replaceAll("\\s+", "");
        List<String> out = new ArrayList<>();
        for (int i = 0; i + 2 <= t.length(); i++) {
            out.add(t.substring(i, i + 2));
        }
        return out;
    }

    static void run(Map<String, String> args) throws Exception {
        String split = args.getOrDefault("split", "dev");
        if (!"dev".equals(split)) {
            throw new IllegalArgumentException("BM25 probe is dev-only");
        }
        String chunker = args.getOrDefault("chunker", Chunker.CHAR_V1);
        var cache = RagEvalMain.loadCache();
        String model = RagEvalMain.cachedModel(args);
        InMemoryRagSearchRepository repo = RagEvalMain.repository(chunker, model, cache);
        AiClient ai = RagEvalMain.cachedAi(model, cache);
        List<RagEvalMain.EvalChunk> chunks = RagEvalMain.chunks(RagEvalMain.corpus(), chunker);

        Map<String, int[]> totals = new LinkedHashMap<>();   // method -> {hits}
        Map<String, double[]> mrr = new LinkedHashMap<>();
        Map<String, Integer> noAnswerEmpty = new LinkedHashMap<>();
        for (String m : List.of("cosine", "bm25", "rrf")) {
            totals.put(m, new int[1]);
            mrr.put(m, new double[1]);
            noAnswerEmpty.put(m, 0);
        }
        int answerable = 0;
        int noAnswer = 0;
        for (RagEvalMain.Query q : RagEvalMain.queries(split)) {
            long session = RagEvalMain.sessionId(q.session());
            List<RagEvalMain.EvalChunk> docs = chunks.stream().filter(c -> c.sessionId() == session).toList();
            float[] qv = ai.embedWithModel(List.of(q.text().strip())).vectors().getFirst();
            List<RagHit> cosine = repo.findNearest(session, model, AiClient.pgVector(qv), TOP).stream()
                    .filter(h -> h.similarity() >= 0.5).toList();
            List<RagHit> bm25 = bm25(q.text(), docs);
            List<RagHit> rrf = rrf(cosine, bm25);
            Map<String, List<RagHit>> lists = Map.of("cosine", cosine, "bm25", bm25, "rrf", rrf);
            if (q.answerable()) {
                answerable++;
            } else {
                noAnswer++;
            }
            for (var e : lists.entrySet()) {
                List<RagHit> top = e.getValue().subList(0, Math.min(3, e.getValue().size()));
                if (q.answerable()) {
                    double r = RagEvalMain.rr(top, q.gold(), 3);
                    totals.get(e.getKey())[0] += r > 0 ? 1 : 0;
                    mrr.get(e.getKey())[0] += r;
                } else if (top.isEmpty()) {
                    noAnswerEmpty.merge(e.getKey(), 1, Integer::sum);
                }
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("row", "bm25probe_" + split + "_" + chunker);
        summary.put("chunker", chunker);
        summary.put("answerable", answerable);
        for (String m : totals.keySet()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("hit3", totals.get(m)[0]);
            s.put("mrr3", RagEvalMain.round(mrr.get(m)[0] / answerable, 4));
            s.put("no_answer_empty", noAnswerEmpty.get(m) + "/" + noAnswer);
            summary.put(m, s);
        }
        summary.put("run_at", OffsetDateTime.now().toString());
        Files.createDirectories(RagEvalMain.OUT.resolve("results"));
        Files.writeString(RagEvalMain.OUT.resolve("results").resolve("bm25probe_" + chunker + ".json"),
                RagEvalMain.JSON.writeValueAsString(summary));
        System.out.println("SUMMARY " + RagEvalMain.JSON.writeValueAsString(summary));
    }

    private static List<RagHit> bm25(String query, List<RagEvalMain.EvalChunk> docs) {
        return new Index(docs).top(query, TOP);
    }

    private static List<RagHit> rrf(List<RagHit> a, List<RagHit> b) {
        return rrf(a, b, RRF_K);
    }

    /**
     * Char-bigram BM25 over one session's chunks (k1=1.2, b=0.75, idf = ln(1 + (N - n + 0.5) / (n + 0.5))). Built once
     * per (session, chunker) for the sealed hybrid row; the arithmetic is the one the dev probe used, so both rank the
     * same way. Hits carry the BM25 score in {@code similarity}; only chunks with score > 0 are returned.
     */
    static final class Index {
        private final List<RagEvalMain.EvalChunk> docs;
        private final List<Map<String, Integer>> tf = new ArrayList<>();
        private final List<Integer> length = new ArrayList<>();
        private final Map<String, Integer> df = new HashMap<>();
        private final double avg;

        Index(List<RagEvalMain.EvalChunk> docs) {
            this.docs = List.copyOf(docs);
            for (RagEvalMain.EvalChunk d : this.docs) {
                List<String> tokens = bigrams(d.content());
                Map<String, Integer> counts = new HashMap<>();
                tokens.forEach(term -> counts.merge(term, 1, Integer::sum));
                counts.keySet().forEach(term -> df.merge(term, 1, Integer::sum));
                tf.add(counts);
                length.add(tokens.size());
            }
            avg = length.stream().mapToInt(Integer::intValue).average().orElse(1);
        }

        double score(String query, int index) {
            Map<String, Integer> counts = tf.get(index);
            double s = 0;
            for (String term : bigrams(query).stream().distinct().toList()) {
                int f = counts.getOrDefault(term, 0);
                if (f == 0) {
                    continue;
                }
                int n = df.getOrDefault(term, 0);
                double idf = Math.log(1 + (docs.size() - n + 0.5) / (n + 0.5));
                s += idf * f * (K1 + 1) / (f + K1 * (1 - B + B * length.get(index) / avg));
            }
            return s;
        }

        /** Top k chunks by score (> 0 only), descending; ties keep corpus order. */
        List<RagHit> top(String query, int k) {
            record Scored(int index, double score) {
            }
            List<Scored> scored = new ArrayList<>();
            for (int i = 0; i < docs.size(); i++) {
                double s = score(query, i);
                if (s > 0) {
                    scored.add(new Scored(i, s));
                }
            }
            return scored.stream().sorted(Comparator.comparingDouble((Scored s) -> -s.score())).limit(Math.max(0, k))
                    .map(s -> {
                        RagEvalMain.EvalChunk c = docs.get(s.index());
                        return new RagHit(c.filename(), c.page(), c.content(), s.score());
                    }).toList();
        }
    }

    /** Identity of a chunk across result lists (file, page, content). */
    static String key(RagHit h) {
        return h.filename() + "|" + h.page() + "|" + h.content();
    }

    /**
     * Reciprocal rank fusion: score(d) = sum over the lists of 1 / (k + rank), rank from 1. Descending score; ties keep
     * the order of first appearance (all of list a before list b). Returned hits are the first-seen instances.
     */
    static List<RagHit> rrf(List<RagHit> a, List<RagHit> b, int k) {
        return rrf(List.of(a, b), k);
    }

    /** Same fusion over any number of lists (ties keep the order of first appearance, earlier lists first). */
    static List<RagHit> rrf(List<List<RagHit>> lists, int k) {
        Map<String, Double> score = new LinkedHashMap<>();
        Map<String, RagHit> byKey = new HashMap<>();
        for (List<RagHit> list : lists) {
            for (int i = 0; i < list.size(); i++) {
                RagHit h = list.get(i);
                String key = key(h);
                score.merge(key, 1.0 / (k + i + 1), Double::sum);
                byKey.putIfAbsent(key, h);
            }
        }
        return score.entrySet().stream().sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .map(e -> byKey.get(e.getKey())).toList();
    }
}
