package com.my.tutipal_back.materials.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.RerankClient;
import com.my.tutipal_back.ai.client.RerankUnavailableException;
import com.my.tutipal_back.rag.config.RagRerankProperties;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.repository.InMemoryRagSearchRepository;
import com.my.tutipal_back.rag.service.RagSearchService;

/**
 * One result row: real RagSearchService + cached embeddings + in-memory exact-cosine repository (+ real HTTP
 * RerankClient against local FastAPI when --mode rerank). search() is called with limit = max(3, N) so the full
 * reordered candidate list is visible for MRR@N; the first 3 are exactly what limit=3 returns (prefix property of
 * both paths), and Hit@3 / MRR@3 / sources use only those.
 */
final class RagEvalSearch {

    /** Modes a search row can run. */
    static final List<String> MODES = List.of("cosine", "rerank", RagEvalHybrid.MODE, RagEvalHybrid3.MODE,
            RagEvalHybrid3.MODE_RERANK);

    /** Harness-only modes: sealed rows need their pre-registration heading, run on v3 only, and take no --label. */
    static final Map<String, String> PREREGISTERED_HEADINGS = Map.of(
            RagEvalHybrid.MODE, "## 14. sealed-v3 하이브리드 사전 등록",
            RagEvalHybrid3.MODE, "## 18. sealed-v3 그래프·3중 하이브리드 사전 등록",
            RagEvalHybrid3.MODE_RERANK, "## 18. sealed-v3 그래프·3중 하이브리드 사전 등록");

    /** Pinned sha256 of the graph extraction caches (one line per chunker: "sha  chunker.jsonl"). */
    static final String GRAPH_PIN_FILE = "graph-cache.sha256";

    /**
     * Pre-registration heading the hybrid row needs in docs/PT-86_RAG_EVAL.md (in addition to the v3 frozen section),
     * so the fusion and adoption rules are committed before any hybrid row is scored.
     */
    static final String HYBRID_PREREGISTERED_HEADING = PREREGISTERED_HEADINGS.get(RagEvalHybrid.MODE);

    private RagEvalSearch() {
    }

    /** One ranking path: RagSearchService::search, or the harness-only hybrid. */
    interface Searcher {
        List<RagHit> search(Long sessionId, String query, int limit);
    }

    /**
     * Hybrid rows are scored only on dev or sealed-v3 (the pre-registered set) and need the pre-registration section;
     * other modes are unaffected.
     */
    static void requireHybridAllowed(String mode, RagEvalMain.SealedSet sealedSet, Path report) throws IOException {
        String heading = PREREGISTERED_HEADINGS.get(mode);
        if (heading == null || sealedSet == null) {
            return;
        }
        if (sealedSet != RagEvalMain.SealedSet.V3) {
            throw new IllegalArgumentException(mode + " is pre-registered for sealed-v3 only, not " + sealedSet.id());
        }
        if (!Files.exists(report) || !Files.readString(report).contains(heading)) {
            throw new IllegalStateException("write the pre-registration (\"" + heading
                    + "\") into docs/PT-86_RAG_EVAL.md before running a sealed " + mode + " row");
        }
    }

    /**
     * Row label (part of the run-once marker name). A sealed hybrid row is always labelled "hybrid-rrf": a free
     * --label would give the same chunker and method a second marker and bypass the once-per-chunker rule (14절).
     */
    static String label(Map<String, String> args, String mode, RagEvalMain.SealedSet sealedSet) {
        String label = args.getOrDefault("label", mode);
        if (PREREGISTERED_HEADINGS.containsKey(mode) && sealedSet != null && args.containsKey("label")) {
            throw new IllegalArgumentException("sealed " + mode + " rows take no custom --label (got " + label + ")");
        }
        return label;
    }

    /**
     * Graph extractions for a three-way hybrid row: every chunk of the chunker must have one (failed extractions count,
     * they are recorded as empty), and on a sealed row the cache file must match its pinned sha256 (18절).
     */
    static Map<String, RagEvalGraph.Extraction> requireGraph(Path graphFile, Path pinFile, List<RagEvalMain.EvalChunk> chunks,
                                                            boolean sealed) throws IOException {
        if (!Files.exists(graphFile)) {
            throw new IllegalStateException("graph cache missing: " + graphFile + " (run graph-extract first)");
        }
        Map<String, RagEvalGraph.Extraction> extractions = RagEvalGraph.loadCache(graphFile);
        long missing = chunks.stream().filter(c -> !extractions.containsKey(RagEvalMain.sha256(c.content()))).count();
        if (missing > 0) {
            throw new IllegalStateException("graph cache incomplete: " + missing + " chunks without an extraction");
        }
        if (sealed) {
            String name = graphFile.getFileName().toString();
            String actual = RagEvalMain.sha256(Files.readAllBytes(graphFile));
            String pinned = !Files.exists(pinFile) ? null : Files.readAllLines(pinFile).stream()
                    .map(l -> l.trim().split("\s+")).filter(p -> p.length == 2 && p[1].equals(name))
                    .map(p -> p[0]).findFirst().orElse(null);
            if (!actual.equalsIgnoreCase(String.valueOf(pinned))) {
                throw new IllegalStateException("graph cache " + name + " does not match " + pinFile.getFileName()
                        + " (pinned " + pinned + ", actual " + actual + "); sealed run aborted");
            }
        }
        return extractions;
    }

    /** Records the latency and outcome of each rerank call. */
    static final class TimedRerankClient extends RerankClient {
        Double lastMs;
        String lastError;

        TimedRerankClient(String baseUrl, String key, Duration timeout) {
            super(baseUrl, key, RagEvalMain.accessHeaders(), timeout);
        }

        void reset() {
            lastMs = null;
            lastError = null;
        }

        @Override
        public double[] rerank(String query, List<String> documents) {
            long started = System.nanoTime();
            try {
                return super.rerank(query, documents);
            } catch (RerankUnavailableException e) {
                lastError = e.reason();
                throw e;
            } catch (RuntimeException e) {
                lastError = e.getClass().getSimpleName();
                throw e;
            } finally {
                lastMs = (System.nanoTime() - started) / 1e6;
            }
        }
    }

    static void run(Map<String, String> args) throws Exception {
        String split = RagEvalMain.split(args);   // "sealed" + --set v2 -> "sealed-v2"
        String chunker = args.getOrDefault("chunker", Chunker.CHAR_V1);
        String mode = args.getOrDefault("mode", "cosine");
        if (!MODES.contains(mode)) {
            throw new IllegalArgumentException("unknown mode " + mode + " " + MODES);
        }
        boolean rerank = "rerank".equals(mode);
        boolean hybrid = RagEvalHybrid.MODE.equals(mode);
        boolean hybrid3 = RagEvalHybrid3.MODE.equals(mode) || RagEvalHybrid3.MODE_RERANK.equals(mode);
        boolean usesReranker = rerank || RagEvalHybrid3.MODE_RERANK.equals(mode);
        int candidates = Integer.parseInt(args.getOrDefault("candidates", "20"));
        String label = label(args, mode, RagEvalMain.SealedSet.ofSplit(split));
        Duration timeout = RagEvalMain.duration(args.getOrDefault("timeout", "10s"));
        Path resultDir = RagEvalMain.OUT.resolve("results");
        Files.createDirectories(resultDir);
        String rowId = RagEvalMain.rowId(split, chunker, label, rerank, candidates);

        RagEvalMain.SealedSet sealedSet = RagEvalMain.SealedSet.ofSplit(split);
        boolean isSealed = sealedSet != null;

        // ---- preflight: everything that can fail without scoring a query, BEFORE the sealed marker ----
        Map<String, Object> sealed = null;
        if (isSealed) {
            sealed = RagEvalMain.requireSealedUnchanged(RagEvalMain.ROOT, sealedSet);   // mismatch -> abort
            RagEvalMain.requireFrozenDecisions(Path.of("../docs/PT-86_RAG_EVAL.md"), sealedSet);
            requireHybridAllowed(mode, sealedSet, Path.of("../docs/PT-86_RAG_EVAL.md"));
            if (Files.exists(SealedRunGuard.marker(resultDir, rowId)) && !SealedRunGuard.retryAllowed(resultDir, rowId)) {
                throw new IllegalStateException("sealed row already scored once: " + rowId);
            }
        }
        var cache = RagEvalMain.loadCache();
        String model = RagEvalMain.cachedModel(args);
        InMemoryRagSearchRepository repo = RagEvalMain.repository(chunker, model, cache);   // every chunk cached
        AiClient ai = RagEvalMain.cachedAi(model, cache);
        List<RagEvalMain.Query> queries = RagEvalMain.queries(split);
        for (RagEvalMain.Query q : queries) {
            ai.embedWithModel(List.of(q.text().strip()));   // every query cached (throws otherwise)
        }
        List<RagEvalMain.EvalChunk> chunks = RagEvalMain.chunks(RagEvalMain.corpus(), chunker);
        Map<String, RagEvalGraph.Extraction> graph = hybrid3
                ? requireGraph(RagEvalGraph.cacheFile(chunker), RagEvalMain.ROOT.resolve(GRAPH_PIN_FILE), chunks, isSealed)
                : null;
        TimedRerankClient reranker = new TimedRerankClient(usesReranker ? args.get("rerank-url") : null,
                RagEvalMain.internalKey(args), timeout);
        if (usesReranker) {
            try {   // endpoint reachable with a synthetic pair (not an eval query, not counted)
                reranker.rerank("preflight", List.of("preflight document"));
            } catch (RuntimeException e) {
                throw new IllegalStateException("rerank endpoint not ready: " + reranker.lastError, e);
            }
            reranker.reset();
        }
        RagRerankProperties props = RagEvalMain.properties(rerank, candidates, timeout);
        RagSearchService service = RagEvalMain.service(ai, repo, reranker, props);
        // hybrid: BM25 indexes are built here, once per session (outside the timed search calls, like a DB index)
        Searcher searcher = hybrid ? new RagEvalHybrid(ai, repo, model, chunks)
                : hybrid3 ? new RagEvalHybrid3(ai, repo, model, chunks, graph, usesReranker ? reranker : null)
                : service::search;
        // hybrids return their whole fused list (<= 2 x 20, 3 x 20; reranked: N=10) so MRR@N covers every candidate
        int callLimit = hybrid ? 2 * RagEvalBm25.TOP : hybrid3 ? 3 * RagEvalBm25.TOP
                : Math.max(RagEvalMain.LIMIT, props.candidates());
        Map<String, String> sessionOfFile = new HashMap<>();
        for (RagEvalMain.Doc d : RagEvalMain.corpus()) {
            sessionOfFile.put(d.filename(), d.session());
        }

        if (isSealed) {
            SealedRunGuard.begin(resultDir, rowId);   // marker only now, right before the first sealed query
        }
        int[] scored = {0};
        try {
            measure(split, chunker, mode, usesReranker, label, rowId, sealed, model, repo, reranker, props, searcher, callLimit,
                    sessionOfFile, queries, timeout, resultDir, scored, args.getOrDefault("rerank-model", ""));
        } catch (Exception e) {
            if (isSealed) {
                SealedRunGuard.recordFailure(resultDir, rowId, e, scored[0]);
            }
            throw e;
        }
    }

    private static void measure(String split, String chunker, String mode, boolean rerank, String label, String rowId,
                                Map<String, Object> sealed, String model, InMemoryRagSearchRepository repo,
                                TimedRerankClient reranker, RagRerankProperties props, Searcher service,
                                int callLimit, Map<String, String> sessionOfFile, List<RagEvalMain.Query> queries,
                                Duration timeout, Path resultDir, int[] scored, String rerankModel) throws Exception {

        for (int i = 0; i < Math.min(RagEvalMain.WARMUP, queries.size()); i++) {   // warm-up, not measured
            RagEvalMain.Query q = queries.get(i);
            service.search(RagEvalMain.sessionId(q.session()), q.text(), callLimit);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        List<Double> searchMs = new ArrayList<>();
        List<Double> rerankMs = new ArrayList<>();
        int answerable = 0;
        int hits = 0;
        double rr3 = 0;
        double rrN = 0;
        int returned = 0;
        int consistent = 0;
        int noAnswer = 0;
        int noAnswerEmpty = 0;
        int leakQueries = 0;
        int leakHits = 0;
        int rerankCalls = 0;
        int rerankErrors = 0;
        int over2s = 0;
        int belowThresholdHits = 0;   // hybrid: BM25-side hits in the top 3 whose cosine similarity is < 0.5
        int belowThresholdQueries = 0;
        int graphMatchedQueries = 0;   // hybrid3: queries with at least one dictionary entity in the text
        for (RagEvalMain.Query q : queries) {
            reranker.reset();
            long started = System.nanoTime();
            List<RagHit> all = service.search(RagEvalMain.sessionId(q.session()), q.text(), callLimit);
            double ms = (System.nanoTime() - started) / 1e6;
            List<RagHit> top = all.subList(0, Math.min(RagEvalMain.LIMIT, all.size()));
            searchMs.add(ms);
            Integer graphMatched = service instanceof RagEvalHybrid3 h3 ? h3.lastMatchedEntities : null;
            graphMatchedQueries += graphMatched != null && graphMatched > 0 ? 1 : 0;
            if (reranker.lastMs != null) {
                rerankCalls++;
                rerankMs.add(reranker.lastMs);
                if (reranker.lastMs > 2000) {
                    over2s++;
                }
                if (reranker.lastError != null) {
                    rerankErrors++;
                }
            }
            int leaks = (int) top.stream().filter(h -> !q.session().equals(sessionOfFile.get(h.filename()))).count();
            leakHits += leaks;
            leakQueries += leaks > 0 ? 1 : 0;
            int below = (int) top.stream().filter(h -> !(h.similarity() >= RagEvalHybrid.MIN_SIMILARITY)).count();
            belowThresholdHits += below;
            belowThresholdQueries += below > 0 ? 1 : 0;
            boolean hit = false;
            double r3 = 0;
            double rn = 0;
            if (q.answerable()) {
                answerable++;
                r3 = RagEvalMain.rr(top, q.gold(), RagEvalMain.LIMIT);
                rn = RagEvalMain.rr(all, q.gold(), all.size());
                hit = r3 > 0;
                hits += hit ? 1 : 0;
                rr3 += r3;
                rrN += rn;
                returned += top.size();
                consistent += (int) top.stream().filter(h -> RagEvalMain.sameSource(h, q.gold())).count();
            } else {
                noAnswer++;
                noAnswerEmpty += top.isEmpty() ? 1 : 0;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", q.id());
            row.put("session", q.session());
            row.put("note", q.note());
            row.put("answerable", q.answerable());
            row.put("hit3", hit);
            row.put("rr3", r3);
            row.put("rrN", rn);
            row.put("search_ms", RagEvalMain.round(ms, 2));
            row.put("rerank_ms", reranker.lastMs == null ? null : RagEvalMain.round(reranker.lastMs, 2));
            row.put("rerank_error", reranker.lastError);
            row.put("returned", all.size());
            if (graphMatched != null) {
                row.put("graph_matched_entities", graphMatched);
            }
            List<Map<String, Object>> tops = new ArrayList<>();
            for (RagHit h : top) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("file", h.filename());
                t.put("page", h.page());
                t.put("similarity", RagEvalMain.round(h.similarity(), 4));
                t.put("match", RagEvalMain.matchesAny(h, q.gold()));
                tops.add(t);
            }
            row.put("top3", tops);
            rows.add(row);
            scored[0]++;
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("row", rowId);
        summary.put("split", split);
        summary.put("chunker", chunker);
        summary.put("mode", mode);
        summary.put("label", label);
        summary.put("candidates", !rerank ? null
                : RagEvalHybrid3.MODE_RERANK.equals(mode) ? RagEvalHybrid3.RERANK_CANDIDATES : props.candidates());
        summary.put("rerank_model", rerank ? rerankModel : null);
        summary.put("embedding_model", model);
        summary.put("chunks", repo.size());
        summary.put("queries", queries.size());
        summary.put("answerable", answerable);
        summary.put("hit3", hits);
        summary.put("hit3_rate", RagEvalMain.round(answerable == 0 ? 0 : (double) hits / answerable, 4));
        summary.put("mrr3", RagEvalMain.round(answerable == 0 ? 0 : rr3 / answerable, 4));
        summary.put("mrrN", RagEvalMain.round(answerable == 0 ? 0 : rrN / answerable, 4));
        summary.put("source_consistency", RagEvalMain.round(returned == 0 ? 0 : (double) consistent / returned, 4));
        summary.put("no_answer", noAnswer);
        summary.put("no_answer_accuracy", RagEvalMain.round(noAnswer == 0 ? 0 : (double) noAnswerEmpty / noAnswer, 4));
        summary.put("leak_queries", leakQueries);
        summary.put("leak_hits", leakHits);
        summary.put("search_p50_ms", RagEvalMain.round(RagEvalMain.percentile(searchMs, 50), 2));
        summary.put("search_p95_ms", RagEvalMain.round(RagEvalMain.percentile(searchMs, 95), 2));
        summary.put("rerank_calls", rerankCalls);
        summary.put("rerank_errors", rerankErrors);
        summary.put("rerank_over_2s", over2s);
        summary.put("rerank_p50_ms", rerankMs.isEmpty() ? null : RagEvalMain.round(RagEvalMain.percentile(rerankMs, 50), 2));
        summary.put("rerank_p95_ms", rerankMs.isEmpty() ? null : RagEvalMain.round(RagEvalMain.percentile(rerankMs, 95), 2));
        if (RagEvalHybrid.MODE.equals(mode)) {   // 14절: fusion parameters and how often BM25 brought in sub-0.5 chunks
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("bm25", "char-bigram k1=" + RagEvalBm25.K1 + " b=" + RagEvalBm25.B + " top=" + RagEvalBm25.TOP);
            h.put("cosine", "top=" + RagEvalBm25.TOP + " similarity>=" + RagEvalHybrid.MIN_SIMILARITY);
            h.put("rrf_k", RagEvalBm25.RRF_K);
            h.put("gate", "empty when no cosine hit >= " + RagEvalHybrid.MIN_SIMILARITY);
            h.put("below_threshold_hits_in_top3", belowThresholdHits);
            h.put("below_threshold_queries", belowThresholdQueries);
            summary.put("hybrid", h);
        }
        if (service instanceof RagEvalHybrid3) {   // 18절: fusion parameters, graph coverage, sub-0.5 hits
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("lists", "cosine top=" + RagEvalBm25.TOP + " similarity>=" + RagEvalHybrid.MIN_SIMILARITY
                    + " | bm25 char-bigram k1=" + RagEvalBm25.K1 + " b=" + RagEvalBm25.B + " top=" + RagEvalBm25.TOP
                    + " | graph dictionary match, hop decay " + RagEvalGraph.HOP_DECAY + " top=" + RagEvalGraph.TOP);
            h.put("rrf_k", RagEvalBm25.RRF_K);
            h.put("gate", "empty when no cosine hit >= " + RagEvalHybrid.MIN_SIMILARITY);
            h.put("rerank_candidates", rerank ? RagEvalHybrid3.RERANK_CANDIDATES : null);
            h.put("graph_cache_sha256", RagEvalMain.sha256(Files.readAllBytes(RagEvalGraph.cacheFile(chunker))));
            h.put("graph_matched_queries", graphMatchedQueries);
            h.put("below_threshold_hits_in_top3", belowThresholdHits);
            h.put("below_threshold_queries", belowThresholdQueries);
            summary.put("hybrid3", h);
        }
        summary.put("timeout_ms", timeout.toMillis());
        summary.put("warmup_excluded", RagEvalMain.WARMUP);
        summary.put("run_at", OffsetDateTime.now().toString());
        if (sealed != null) {
            summary.put("sealed_sha256", sealed);
        }
        if (RagEvalMain.SealedSet.V3.split().equals(split)) {   // secondary report (11절): the 60 new queries only
            summary.put("subset_new60", subset(rows, queries, newInV3(queries)));
        }

        StringBuilder lines = new StringBuilder();
        for (Map<String, Object> r : rows) {
            lines.append(RagEvalMain.JSON.writeValueAsString(r)).append('\n');
        }
        Files.writeString(resultDir.resolve(rowId + ".jsonl"), lines, StandardCharsets.UTF_8);
        Files.writeString(resultDir.resolve("summary.jsonl"), RagEvalMain.JSON.writeValueAsString(summary) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        System.out.println("SUMMARY " + RagEvalMain.JSON.writeValueAsString(summary));
    }

    /** Ids of v3 queries that are not carried over from sealed-v2 (the 60 new ones). */
    static Set<String> newInV3(List<RagEvalMain.Query> v3) throws IOException {
        Set<String> carried = new HashSet<>();
        RagEvalMain.queries(RagEvalMain.SealedSet.V2.split()).forEach(q -> carried.add(q.id()));
        Set<String> out = new HashSet<>();
        v3.stream().map(RagEvalMain.Query::id).filter(id -> !carried.contains(id)).forEach(out::add);
        return out;
    }

    /**
     * Same quality metrics as the row summary (Hit@3, MRR@3, source consistency, no-answer accuracy) restricted to
     * the given query ids, from the per-query rows (top3 file/page) and the gold of each query.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> subset(List<Map<String, Object>> rows, List<RagEvalMain.Query> queries,
                                      Set<String> ids) {
        Map<String, RagEvalMain.Query> byId = new HashMap<>();
        queries.forEach(q -> byId.put(q.id(), q));
        int answerable = 0;
        int hits = 0;
        double rr3 = 0;
        int returned = 0;
        int consistent = 0;
        int noAnswer = 0;
        int noAnswerEmpty = 0;
        for (Map<String, Object> row : rows) {
            String id = (String) row.get("id");
            if (!ids.contains(id)) {
                continue;
            }
            RagEvalMain.Query q = byId.get(id);
            List<Map<String, Object>> top = (List<Map<String, Object>>) row.get("top3");
            if (q.answerable()) {
                answerable++;
                hits += Boolean.TRUE.equals(row.get("hit3")) ? 1 : 0;
                rr3 += ((Number) row.get("rr3")).doubleValue();
                returned += top.size();
                for (Map<String, Object> t : top) {
                    String file = (String) t.get("file");
                    Object page = t.get("page");
                    consistent += q.gold().stream().anyMatch(g -> g.basename().equals(file)
                            && (g.page() == null || g.page().equals(page))) ? 1 : 0;
                }
            } else {
                noAnswer++;
                noAnswerEmpty += top.isEmpty() ? 1 : 0;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queries", answerable + noAnswer);
        out.put("answerable", answerable);
        out.put("hit3", hits);
        out.put("mrr3", RagEvalMain.round(answerable == 0 ? 0 : rr3 / answerable, 4));
        out.put("source_consistency", RagEvalMain.round(returned == 0 ? 0 : (double) consistent / returned, 4));
        out.put("no_answer", noAnswer);
        out.put("no_answer_accuracy", RagEvalMain.round(noAnswer == 0 ? 0 : (double) noAnswerEmpty / noAnswer, 4));
        return out;
    }
}
