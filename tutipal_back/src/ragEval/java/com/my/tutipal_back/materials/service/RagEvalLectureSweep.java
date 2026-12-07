package com.my.tutipal_back.materials.service;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import tools.jackson.databind.JsonNode;

import com.my.tutipal_back.ai.client.AiClient;

/**
 * Lecture-PDF retrieval with and without OCR text (docs/RAG_LECTURE_EVAL.md). Same pages, only the OCR column differs.
 * <pre>
 * lecture-eval [--split dev] [--chunkers char800-v1,slide-v1,...] [--ollama-url http://127.0.0.1:11434]
 *     env RAG_LECTURE_QUERIES, RAG_PAGES_OUT, RAG_LECTURE_CACHE (embedding cache JSONL), RAG_LECTURE_OUT (result JSON)
 * </pre>
 * Conditions: ocr off/on x chunker char800-v1/section-v1/slide-v1 (exactly as MaterialIndexWorker chunks) x scope
 * file/pool, plus slide-v1@500/700/1000/2000/3000/max (same rules, other limits than the production 1500; max = whole runs of the
 * same heading). A slide-v1 chunk hits when a gold page is one of
 * the slides it merged.
 * "file" searches only the query's own PDF (one class session holding that lecture); "pool" searches all 26 files.
 * Ranking is exact cosine (bge-m3 via Ollama /api/embed, the vectors FastAPI passes through). A query is hit at rank r
 * when the r-th chunk is from its file and a gold page and holds every key of that gold entry. operational@3 also
 * needs similarity >= 0.5 (RagSearchService.MIN_SIMILARITY, top-3 like TutorService). Unanswerable queries count as
 * rejected when even the best chunk is below 0.5. The cache holds vectors of lecture text: keep it out of the repo.
 */
final class RagEvalLectureSweep {

    static final double MIN_SIMILARITY = RagEvalSweep.MIN_SIMILARITY;
    static final String CACHE_MODEL = "ollama:bge-m3:1024";
    /** slide-v1 with another limit than SlideChunker.MAX_CHARS ("@max" = no limit): evaluation only, not chunker names. */
    static final String SLIDE_1000 = Chunker.SLIDE_V1 + "@1000";
    static final List<String> CHUNKERS = List.of(Chunker.CHAR_V1, Chunker.SECTION_V1, Chunker.SLIDE_V1 + "@500",
            Chunker.SLIDE_V1 + "@700", SLIDE_1000, Chunker.SLIDE_V1, Chunker.SLIDE_V1 + "@2000",
            Chunker.SLIDE_V1 + "@3000", Chunker.SLIDE_V1 + "@max");

    /** The character limit of a slide-v1 variant name. */
    static int slideLimit(String chunker) {
        if (chunker.equals(Chunker.SLIDE_V1)) {
            return SlideChunker.MAX_CHARS;
        }
        String limit = chunker.substring(Chunker.SLIDE_V1.length() + 1);
        return limit.equals("max") ? Integer.MAX_VALUE / 4 : Integer.parseInt(limit);
    }

    /** pages: the pages whose text is in the chunk (one for char800/section, the contributing slides for slide-v1). */
    record Chunk(String file, int page, List<Integer> pages, String content) {
        Chunk(String file, int page, String content) {
            this(file, page, List.of(page), content);
        }
    }

    /** Rank (1-based, 0 = not in top 10) of the first hit, the best similarity, and the hit's similarity. */
    record Outcome(String id, boolean answerable, boolean needsOcr, int rank, double top1, double hitSim) {
    }

    private RagEvalLectureSweep() {
    }

    /** The page text production would index: with OCR, the OCR text after the PDFBox text (MaterialPageOcr.apply). */
    static AiClient.Page page(RagEvalLecture.Page p, boolean ocr) {
        if (!ocr || p.ocr().isBlank()) {
            return new AiClient.Page(p.page(), p.pdfbox());
        }
        String base = p.pdfbox().strip();
        return new AiClient.Page(p.page(), base.isEmpty() ? p.ocr().strip() : base + "\n\n" + p.ocr().strip());
    }

    /** MaterialIndexWorker.chunk for one file. */
    static List<Chunk> chunks(String file, List<AiClient.Page> pages, String chunker) {
        if (chunker.startsWith(Chunker.SLIDE_V1)) {
            return SlideChunker.spans(pages, slideLimit(chunker)).stream()
                    .map(s -> new Chunk(file, s.firstPage(), s.pages(), s.content())).toList();
        }
        List<Chunker.Chunk> made = Chunker.SECTION_V1.equals(chunker) ? Chunker.split(pages)
                : pages.stream().flatMap(pg -> Chunker.split(pg.text(), 800, 100).stream()
                        .map(c -> new Chunker.Chunk(pg.page(), List.of(), c))).toList();
        return made.stream().map(c -> new Chunk(file, c.page(), c.content())).toList();
    }

    static boolean hit(Chunk c, RagEvalLecture.Query q) {
        return c.file().equals(q.file()) && q.gold().stream()
                .anyMatch(g -> c.pages().contains(g.page()) && RagEvalLecture.containsAll(c.content(), g.keys()));
    }

    static double cosine(float[] a, float[] b) {
        double d = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            d += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : d / Math.sqrt(na * nb);
    }

    static Outcome evaluate(RagEvalLecture.Query q, boolean needsOcr, float[] qv, List<Chunk> pool, List<float[]> vectors) {
        double[] sims = new double[pool.size()];
        for (int i = 0; i < pool.size(); i++) {
            sims[i] = cosine(qv, vectors.get(i));
        }
        List<Integer> order = IntStream.range(0, pool.size()).boxed()
                .sorted(Comparator.<Integer>comparingDouble(i -> -sims[i]).thenComparingInt(i -> i)).toList();
        int rank = 0;
        double hitSim = 0;
        for (int r = 0; r < Math.min(10, order.size()); r++) {
            if (hit(pool.get(order.get(r)), q)) {
                rank = r + 1;
                hitSim = sims[order.get(r)];
                break;
            }
        }
        double top1 = order.isEmpty() ? 0 : sims[order.getFirst()];
        return new Outcome(q.id(), q.answerable(), needsOcr, rank, top1, hitSim);
    }

    static Map<String, Object> aggregate(List<Outcome> outcomes) {
        Map<String, Object> row = new LinkedHashMap<>();
        List<Outcome> ans = outcomes.stream().filter(Outcome::answerable).toList();
        row.put("answerable", ans.size());
        row.putAll(metrics("", ans));
        row.putAll(metrics("ocr_only_", ans.stream().filter(Outcome::needsOcr).toList()));
        row.putAll(metrics("text_", ans.stream().filter(o -> !o.needsOcr()).toList()));
        List<Outcome> unans = outcomes.stream().filter(o -> !o.answerable()).toList();
        row.put("unanswerable", unans.size());
        row.put("unanswerable_rejected", unans.stream().filter(o -> o.top1() < MIN_SIMILARITY).count());
        return row;
    }

    private static Map<String, Object> metrics(String prefix, List<Outcome> v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(prefix + "n", v.size());
        for (int k : new int[] {1, 3, 5}) {
            m.put(prefix + "recall@" + k, share(v, o -> o.rank() > 0 && o.rank() <= k));
        }
        m.put(prefix + "mrr@10", v.isEmpty() ? 0 : RagEvalMain.round(v.stream()
                .mapToDouble(o -> o.rank() == 0 ? 0 : 1.0 / o.rank()).average().orElse(0), 3));
        m.put(prefix + "operational@3", share(v, o -> o.rank() > 0 && o.rank() <= 3 && o.hitSim() >= MIN_SIMILARITY));
        return m;
    }

    private static double share(List<Outcome> v, java.util.function.Predicate<Outcome> p) {
        return v.isEmpty() ? 0 : RagEvalMain.round((double) v.stream().filter(p).count() / v.size(), 3);
    }

    // ---- run ----

    static void run(Map<String, String> args) throws Exception {
        String split = args.getOrDefault("split", "dev");
        String ollama = args.getOrDefault("ollama-url", "http://127.0.0.1:11434");
        Path queriesFile = Path.of(RagEvalProfile.option(args, "queries", "RAG_LECTURE_QUERIES", null));
        Path pagesDir = Path.of(RagEvalProfile.option(args, "pages", "RAG_PAGES_OUT", null));
        Path cacheFile = Path.of(RagEvalProfile.option(args, "cache", "RAG_LECTURE_CACHE", null));
        Path outFile = Path.of(RagEvalProfile.option(args, "out", "RAG_LECTURE_OUT", null));
        List<String> chunkers = args.containsKey("chunkers") ? List.of(args.get("chunkers").split(",")) : CHUNKERS;
        for (String chunker : chunkers) {
            if (!CHUNKERS.contains(chunker)) {
                throw new IllegalArgumentException("--chunkers: one of " + CHUNKERS);
            }
        }
        if (!RagEvalLecture.SPLITS.contains(split)) {
            throw new IllegalArgumentException("--split must be dev or sealed");
        }
        if ("sealed".equals(split) && !args.containsKey("chunkers")) {
            // sealed is measured once with the settings chosen on dev, never swept
            throw new IllegalArgumentException("--split sealed needs --chunkers (the settings chosen on dev)");
        }
        List<RagEvalLecture.Query> all = RagEvalLecture.queries(queriesFile);
        Map<String, Map<Integer, RagEvalLecture.Page>> pages = RagEvalLecture.pages(pagesDir);
        List<String> problems = RagEvalLecture.problems(all, pages);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("query set has problems (run lecture-check): " + problems.getFirst());
        }
        List<RagEvalLecture.Query> queries = all.stream().filter(q -> q.split().equals(split)).toList();

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        Map<String, float[]> cache = loadCache(cacheFile);
        embedMissing(http, ollama, cache, cacheFile, queries.stream().map(q -> q.text().strip()).toList());

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> perQuery = new LinkedHashMap<>();
        for (String chunker : chunkers) {
            for (boolean ocr : new boolean[] {false, true}) {
                Map<String, List<Chunk>> byFile = new LinkedHashMap<>();
                for (var e : pages.entrySet()) {
                    List<AiClient.Page> made = e.getValue().values().stream().map(p -> page(p, ocr)).toList();
                    byFile.put(e.getKey(), chunks(e.getKey(), made, chunker));
                }
                List<Chunk> pool = byFile.values().stream().flatMap(List::stream).toList();
                embedMissing(http, ollama, cache, cacheFile, pool.stream().map(Chunk::content).toList());
                for (String scope : List.of("file", "pool")) {
                    List<Outcome> outcomes = new ArrayList<>();
                    for (RagEvalLecture.Query q : queries) {
                        List<Chunk> candidates = "file".equals(scope) ? byFile.get(q.file()) : pool;
                        List<float[]> vectors = candidates.stream().map(c -> cache.get(RagEvalMain.sha256(c.content())))
                                .toList();
                        boolean needsOcr = q.answerable() && !RagEvalLecture.withoutOcr(q, pages.get(q.file()));
                        outcomes.add(evaluate(q, needsOcr, cache.get(RagEvalMain.sha256(q.text().strip())),
                                candidates, vectors));
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("chunker", chunker);
                    row.put("ocr", ocr ? "on" : "off");
                    row.put("scope", scope);
                    row.put("chunks", pool.size());
                    row.put("avg_chars", RagEvalMain.round(pool.stream().mapToInt(c -> c.content().length())
                            .average().orElse(0), 1));
                    row.putAll(aggregate(outcomes));
                    rows.add(row);
                    perQuery.put(chunker + "/" + (ocr ? "on" : "off") + "/" + scope, outcomes.stream()
                            .map(o -> Map.of("id", o.id(), "rank", o.rank(), "top1", RagEvalMain.round(o.top1(), 3)))
                            .toList());
                    System.out.printf("%-15s ocr=%-3s %-4s chunks=%4d | R@1 %.3f R@3 %.3f R@5 %.3f MRR %.3f op@3 %.3f "
                                    + "| ocr-only R@3 %.3f text R@3 %.3f | unans rejected %s/%s%n",
                            chunker, ocr ? "on" : "off", scope, pool.size(), row.get("recall@1"), row.get("recall@3"),
                            row.get("recall@5"), row.get("mrr@10"), row.get("operational@3"),
                            row.get("ocr_only_recall@3"), row.get("text_recall@3"),
                            row.get("unanswerable_rejected"), row.get("unanswerable"));
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("split", split);
        result.put("queries", queries.size());
        result.put("queries_sha256", RagEvalMain.sha256(Files.readAllBytes(queriesFile)));
        result.put("rows", rows);
        result.put("per_query", perQuery);
        Files.createDirectories(outFile.toAbsolutePath().getParent());
        Files.writeString(outFile, RagEvalMain.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        System.out.println("wrote " + outFile);
    }

    // ---- embedding cache: {"sha", "vector"} per line, model fixed to bge-m3 ----

    static Map<String, float[]> loadCache(Path file) throws Exception {
        Map<String, float[]> out = new HashMap<>();
        if (!Files.exists(file)) {
            return out;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode n = RagEvalMain.JSON.readTree(line);
            if (!CACHE_MODEL.equals(n.path("model").asString())) {
                continue;
            }
            JsonNode v = n.get("vector");
            float[] f = new float[v.size()];
            for (int i = 0; i < f.length; i++) {
                f[i] = (float) v.get(i).doubleValue();
            }
            out.put(n.get("sha").asString(), f);
        }
        return out;
    }

    private static void embedMissing(HttpClient http, String url, Map<String, float[]> cache, Path file,
                                     List<String> texts) throws Exception {
        List<String> missing = texts.stream().distinct().filter(t -> !cache.containsKey(RagEvalMain.sha256(t))).toList();
        if (missing.isEmpty()) {
            return;
        }
        System.out.println("embedding " + missing.size() + " texts");
        Files.createDirectories(file.toAbsolutePath().getParent());
        for (int from = 0; from < missing.size(); from += 32) {
            List<String> batch = missing.subList(from, Math.min(missing.size(), from + 32));
            List<float[]> vectors = RagEvalSweep.ollamaEmbed(http, url, "bge-m3", batch);
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < batch.size(); i++) {
                String sha = RagEvalMain.sha256(batch.get(i));
                cache.put(sha, vectors.get(i));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("model", CACHE_MODEL);
                row.put("sha", sha);
                row.put("vector", vectors.get(i));
                lines.append(RagEvalMain.JSON.writeValueAsString(row)).append('\n');
            }
            Files.writeString(file, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
