package com.my.tutipal_back.materials.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import com.my.tutipal_back.ai.client.AiClient;

import tools.jackson.databind.JsonNode;

/**
 * Chunk size x overlap x top-k sweep (plus similarity-threshold and distance-metric checks) over the PT-86 corpus.
 * <pre>
 * sweep [--ollama-url http://127.0.0.1:11434] [--ollama-model bge-m3] [--sizes 200,300,...] [--out FILE]
 * </pre>
 * Exploratory: it reads dev + sealed-v3 queries together (110 queries) and writes no run-once markers, so it is not a
 * sealed measurement. Chunk embeddings come straight from Ollama /api/embed (FastAPI passes that response through
 * unchanged) and are cached in the same embeddings.jsonl under kind "sweep"; query vectors must already be cached by
 * {@code embed}. Ranking is exact cosine within the query's session, like InMemoryRagSearchRepository.
 */
final class RagEvalSweep {

    static final String KIND = "sweep";
    static final int[] KS = {1, 2, 3, 4, 5, 6, 8, 10};
    static final int MAX_K = 10;
    /** TutorService.materialPrompt cuts each chunk to this many characters. */
    static final int PROMPT_CHARS = 1500;
    /** RagSearchService.MIN_SIMILARITY. */
    static final double MIN_SIMILARITY = 0.5;
    /** Lenient hit: the chunk holds the first or last 60% of the anchor (anchor cut by a chunk boundary). */
    static final double LENIENT_FRACTION = 0.6;
    static final List<String> SPLITS = List.of("dev", "sealed-v3");
    static final double[] FLOORS = {0.40, 0.45, MIN_SIMILARITY};

    record Cfg(String id, String chunker, int size, int overlap) {
    }

    record Q(String split, RagEvalMain.Query query) {
    }

    /** One query's outcome for one setting. Ranks are 1-based over the full session ranking, 0 = never hit. */
    record Outcome(String id, String split, boolean answerable, int strictRank, int lenientRank, double top1,
                   double strictSim, int[] charsAt, double[] simAt, int[] lenAt, boolean metricsAgree) {
    }

    private RagEvalSweep() {
    }

    static void run(Map<String, String> args) throws Exception {
        String ollama = args.getOrDefault("ollama-url", "http://127.0.0.1:11434");
        String ollamaModel = args.getOrDefault("ollama-model", "bge-m3");
        String model = RagEvalMain.cachedModel(Map.of("model", args.getOrDefault("model", "ollama:bge-m3:1024")));
        List<Integer> sizes = new ArrayList<>();
        for (String s : args.getOrDefault("sizes", "200,300,400,600,800,1000,1200,1500").split(",")) {
            sizes.add(Integer.parseInt(s.strip()));
        }
        List<Cfg> cfgs = new ArrayList<>();
        for (int size : sizes) {
            cfgs.add(new Cfg("char" + size + "-o0", Chunker.CHAR_V1, size, 0));
            cfgs.add(new Cfg("char" + size + "-o" + size / 8, Chunker.CHAR_V1, size, size / 8));
        }
        cfgs.add(new Cfg("section-v1", Chunker.SECTION_V1, 800, 0));

        Map<String, float[]> cache = RagEvalMain.loadCache();
        List<RagEvalMain.Doc> docs = RagEvalMain.corpus();
        List<Q> queries = queries();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        checkSameVectors(http, ollama, ollamaModel, model, cache, queries.getFirst().query().text().strip());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("measured_at", OffsetDateTime.now().toString());
        report.put("model", model);
        report.put("queries", Map.of("total", queries.size(),
                "answerable", queries.stream().filter(q -> q.query().answerable()).count()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Cfg cfg : cfgs) {
            List<RagEvalMain.EvalChunk> chunks = chunks(docs, cfg);
            embedMissing(http, ollama, ollamaModel, model, cache, chunks.stream().map(RagEvalMain.EvalChunk::content).toList());
            List<Outcome> outcomes = new ArrayList<>();
            for (Q q : queries) {
                outcomes.add(evaluate(q, chunks, model, cache));
            }
            Map<String, Object> row = aggregate(cfg, chunks, outcomes);
            rows.add(row);
            System.out.printf("%-14s chunks=%4d avg=%4.0f R@1=%.3f R@3=%.3f R@5=%.3f R@10=%.3f ctx@3=%5.0f metricsAgree=%s%n",
                    cfg.id(), chunks.size(), row.get("avg_chars"), recall(row, "strict", 1), recall(row, "strict", 3),
                    recall(row, "strict", 5), recall(row, "strict", 10), ctx(row, 3), row.get("metrics_agree"));
        }
        report.put("rows", rows);
        Path out = Path.of(args.getOrDefault("out", RagEvalMain.OUT.resolve("results/sweep.json").toString()));
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, RagEvalMain.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        System.out.println("wrote " + out);
    }

    @SuppressWarnings("unchecked")
    private static double recall(Map<String, Object> row, String mode, int k) {
        return (double) ((Map<String, Object>) ((Map<String, Object>) row.get("recall")).get(mode)).get("@" + k);
    }

    @SuppressWarnings("unchecked")
    private static double ctx(Map<String, Object> row, int k) {
        return (double) ((Map<String, Object>) row.get("prompt_chars")).get("@" + k);
    }

    static List<Q> queries() throws IOException {
        List<Q> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String split : SPLITS) {
            for (RagEvalMain.Query q : RagEvalMain.queries(split)) {
                if (seen.add(q.text().strip())) {
                    out.add(new Q(split, q));
                }
            }
        }
        return out;
    }

    static List<RagEvalMain.EvalChunk> chunks(List<RagEvalMain.Doc> docs, Cfg cfg) {
        if (Chunker.SECTION_V1.equals(cfg.chunker())) {
            return RagEvalMain.chunks(docs, Chunker.SECTION_V1);
        }
        List<RagEvalMain.EvalChunk> out = new ArrayList<>();
        for (RagEvalMain.Doc doc : docs) {
            for (AiClient.Page page : doc.pages()) {
                for (String content : Chunker.split(page.text(), cfg.size(), cfg.overlap())) {
                    out.add(new RagEvalMain.EvalChunk(doc.session(), doc.sessionId(), doc.filename(), page.page(), content));
                }
            }
        }
        return out;
    }

    static Outcome evaluate(Q q, List<RagEvalMain.EvalChunk> chunks, String model, Map<String, float[]> cache) {
        RagEvalMain.Query query = q.query();
        float[] qv = cache.get(RagEvalMain.key(RagEvalMain.QUERY_KIND, model, RagEvalMain.sha256(query.text().strip())));
        if (qv == null) {
            throw new IllegalStateException("query embedding not cached: " + query.id() + " (run embed first)");
        }
        long session = RagEvalMain.sessionId(query.session());
        List<RagEvalMain.EvalChunk> pool = chunks.stream().filter(c -> c.sessionId() == session).toList();
        int n = pool.size();
        double[] cos = new double[n];
        double[] dot = new double[n];
        double[] l2 = new double[n];
        for (int i = 0; i < n; i++) {
            float[] v = cache.get(RagEvalMain.key(KIND, model, RagEvalMain.sha256(pool.get(i).content())));
            double d = 0;
            double na = 0;
            double nb = 0;
            double sq = 0;
            for (int j = 0; j < v.length; j++) {
                d += (double) qv[j] * v[j];
                na += (double) qv[j] * qv[j];
                nb += (double) v[j] * v[j];
                double diff = (double) qv[j] - v[j];
                sq += diff * diff;
            }
            dot[i] = d;
            cos[i] = d / (Math.sqrt(na) * Math.sqrt(nb));
            l2[i] = Math.sqrt(sq);
        }
        List<Integer> byCos = order(n, Comparator.comparingDouble(i -> -cos[i]));
        List<Integer> byDot = order(n, Comparator.comparingDouble(i -> -dot[i]));
        List<Integer> byL2 = order(n, Comparator.comparingDouble(i -> l2[i]));
        int top = Math.min(MAX_K, n);
        boolean agree = byCos.subList(0, top).equals(byDot.subList(0, top)) && byCos.subList(0, top).equals(byL2.subList(0, top));

        int strict = 0;
        int lenient = 0;
        double strictSim = Double.NaN;
        for (int r = 0; r < n && (strict == 0 || lenient == 0); r++) {
            RagEvalMain.EvalChunk c = pool.get(byCos.get(r));
            if (strict == 0 && hit(c, query.gold(), false)) {
                strict = r + 1;
                strictSim = cos[byCos.get(r)];
            }
            if (lenient == 0 && hit(c, query.gold(), true)) {
                lenient = r + 1;
            }
        }
        int[] charsAt = new int[MAX_K + 1];
        double[] simAt = new double[MAX_K + 1];
        int[] lenAt = new int[MAX_K + 1];
        for (int k = 1; k <= MAX_K; k++) {
            lenAt[k] = k <= n ? Math.min(PROMPT_CHARS, pool.get(byCos.get(k - 1)).content().length()) : 0;
            simAt[k] = k <= n ? cos[byCos.get(k - 1)] : Double.NEGATIVE_INFINITY;
            charsAt[k] = charsAt[k - 1] + lenAt[k];
        }
        return new Outcome(query.id(), q.split(), query.answerable(), strict, lenient, n == 0 ? 0 : cos[byCos.getFirst()],
                strictSim, charsAt, simAt, lenAt, agree);
    }

    /** Ties broken by chunk order so all three metrics are compared on the same footing. */
    private static List<Integer> order(int n, Comparator<Integer> by) {
        return IntStream.range(0, n).boxed().sorted(by.thenComparingInt(i -> i)).toList();
    }

    static boolean hit(RagEvalMain.EvalChunk c, List<RagEvalMain.Gold> gold, boolean lenient) {
        String content = RagEvalMain.norm(c.content());
        for (RagEvalMain.Gold g : gold) {
            if (!g.basename().equals(c.filename()) || (g.page() != null && !g.page().equals(c.page()))) {
                continue;
            }
            String a = RagEvalMain.norm(g.anchor());
            if (content.contains(a)) {
                return true;
            }
            if (lenient) {
                int len = (int) Math.ceil(a.length() * LENIENT_FRACTION);
                if (content.contains(a.substring(0, len)) || content.contains(a.substring(a.length() - len))) {
                    return true;
                }
            }
        }
        return false;
    }

    static Map<String, Object> aggregate(Cfg cfg, List<RagEvalMain.EvalChunk> chunks, List<Outcome> outcomes) {
        List<Outcome> ans = outcomes.stream().filter(Outcome::answerable).toList();
        List<Outcome> unans = outcomes.stream().filter(o -> !o.answerable()).toList();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", cfg.id());
        row.put("chunker", cfg.chunker());
        row.put("size", cfg.size());
        row.put("overlap", cfg.overlap());
        row.put("chunks", chunks.size());
        row.put("avg_chars", RagEvalMain.round(chunks.stream().mapToInt(c -> c.content().length()).average().orElse(0), 1));

        Map<String, Object> recall = new LinkedHashMap<>();
        for (String mode : List.of("strict", "lenient")) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int k : KS) {
                m.put("@" + k, RagEvalMain.round(ans.stream().filter(o -> within(rank(o, mode), k)).count() / (double) ans.size(), 4));
            }
            m.put("mrr@10", RagEvalMain.round(ans.stream().mapToDouble(o -> within(rank(o, mode), MAX_K) ? 1.0 / rank(o, mode) : 0)
                    .average().orElse(0), 4));
            recall.put(mode, m);
        }
        row.put("recall", recall);
        Map<String, Object> perSplit = new LinkedHashMap<>();
        for (String split : SPLITS) {
            List<Outcome> s = ans.stream().filter(o -> o.split().equals(split)).toList();
            perSplit.put(split, Map.of("answerable", s.size(),
                    "hit@3", s.stream().filter(o -> within(o.strictRank(), 3)).count(),
                    "hit@5", s.stream().filter(o -> within(o.strictRank(), 5)).count()));
        }
        row.put("per_split_strict", perSplit);
        // Operational path: top 3 with the 0.5 floor (what TutorService gets today).
        row.put("operational_hit@3", ans.stream().filter(o -> within(o.strictRank(), 3) && o.strictSim() >= MIN_SIMILARITY).count());

        Map<String, Object> chars = new LinkedHashMap<>();
        for (int k : KS) {
            chars.put("@" + k, RagEvalMain.round(outcomes.stream().mapToInt(o -> o.charsAt()[k]).average().orElse(0), 0));
        }
        row.put("prompt_chars", chars);

        // Operational path per floor: top k AND similarity >= floor (RagSearchService drops the rest before the limit).
        List<Map<String, Object>> floors = new ArrayList<>();
        for (double floor : FLOORS) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("floor", floor);
            Map<String, Object> hits = new LinkedHashMap<>();
            Map<String, Object> fc = new LinkedHashMap<>();
            for (int k : KS) {
                hits.put("@" + k, ans.stream().filter(o -> within(o.strictRank(), k) && o.strictSim() >= floor).count());
                fc.put("@" + k, RagEvalMain.round(outcomes.stream().mapToInt(o -> floorChars(o, k, floor)).average().orElse(0), 0));
            }
            f.put("answerable_hits", hits);
            f.put("prompt_chars", fc);
            floors.add(f);
        }
        row.put("operational", floors);

        List<Map<String, Object>> thresholds = new ArrayList<>();
        for (int t = 30; t <= 80; t += 5) {
            double th = t / 100.0;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("threshold", th);
            m.put("unanswerable_abstained", unans.stream().filter(o -> o.top1() < th).count());
            m.put("answerable_abstained", ans.stream().filter(o -> o.top1() < th).count());
            m.put("answerable_hit@3", ans.stream().filter(o -> within(o.strictRank(), 3) && o.strictSim() >= th).count());
            thresholds.add(m);
        }
        row.put("unanswerable", unans.size());
        row.put("answerable", ans.size());
        row.put("thresholds", thresholds);
        row.put("top1_similarity", Map.of(
                "answerable_p10_p50_p90", pcts(ans.stream().map(Outcome::top1).toList()),
                "unanswerable_p10_p50_p90", pcts(unans.stream().map(Outcome::top1).toList())));
        row.put("metrics_agree", outcomes.stream().allMatch(Outcome::metricsAgree));
        row.put("metrics_disagree_queries", outcomes.stream().filter(o -> !o.metricsAgree()).map(Outcome::id).toList());

        List<Map<String, Object>> per = new ArrayList<>();
        for (Outcome o : ans) {
            per.add(Map.of("id", o.id(), "strict_rank", o.strictRank(), "lenient_rank", o.lenientRank()));
        }
        row.put("per_query", per);
        return row;
    }

    static int floorChars(Outcome o, int k, double floor) {
        int sum = 0;
        for (int i = 1; i <= k; i++) {
            if (o.simAt()[i] >= floor) {
                sum += o.lenAt()[i];
            }
        }
        return sum;
    }

    private static List<Double> pcts(List<Double> v) {
        return List.of(RagEvalMain.round(RagEvalMain.percentile(v, 10), 3), RagEvalMain.round(RagEvalMain.percentile(v, 50), 3),
                RagEvalMain.round(RagEvalMain.percentile(v, 90), 3));
    }

    private static int rank(Outcome o, String mode) {
        return "strict".equals(mode) ? o.strictRank() : o.lenientRank();
    }

    private static boolean within(int rank, int k) {
        return rank > 0 && rank <= k;
    }

    // ---- embeddings straight from Ollama ----

    private static List<float[]> ollamaEmbed(HttpClient http, String url, String ollamaModel, List<String> texts)
            throws IOException, InterruptedException {
        String body = RagEvalMain.JSON.writeValueAsString(Map.of("model", ollamaModel, "input", texts));
        HttpRequest req = HttpRequest.newBuilder(URI.create(url + "/api/embed")).timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) {
            throw new IllegalStateException("ollama embed " + res.statusCode());
        }
        JsonNode vectors = RagEvalMain.JSON.readTree(res.body()).get("embeddings");
        if (vectors == null || vectors.size() != texts.size()) {
            throw new IllegalStateException("ollama embed: vector count mismatch");
        }
        List<float[]> out = new ArrayList<>();
        for (JsonNode v : vectors) {
            if (v.size() != 1024) {
                throw new IllegalStateException("ollama embed: dimension " + v.size());
            }
            float[] f = new float[v.size()];
            for (int i = 0; i < f.length; i++) {
                f[i] = (float) v.get(i).doubleValue();
            }
            out.add(f);
        }
        return out;
    }

    /** The cached query vector (made through FastAPI) and a fresh Ollama vector must be the same vector. */
    private static void checkSameVectors(HttpClient http, String url, String ollamaModel, String model,
                                         Map<String, float[]> cache, String text) throws IOException, InterruptedException {
        float[] cached = cache.get(RagEvalMain.key(RagEvalMain.QUERY_KIND, model, RagEvalMain.sha256(text)));
        if (cached == null) {
            throw new IllegalStateException("query embeddings not cached; run embed first");
        }
        float[] fresh = ollamaEmbed(http, url, ollamaModel, List.of(text)).getFirst();
        double d = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < fresh.length; i++) {
            d += (double) cached[i] * fresh[i];
            na += (double) cached[i] * cached[i];
            nb += (double) fresh[i] * fresh[i];
        }
        double cos = d / Math.sqrt(na * nb);
        System.out.printf("vector check: cached (FastAPI) vs direct Ollama cosine = %.6f%n", cos);
        if (cos < 0.999) {
            throw new IllegalStateException("direct Ollama vectors differ from the cached FastAPI vectors (cos " + cos + ")");
        }
    }

    private static void embedMissing(HttpClient http, String url, String ollamaModel, String model,
                                     Map<String, float[]> cache, List<String> texts) throws IOException, InterruptedException {
        List<String> missing = texts.stream().distinct()
                .filter(t -> !cache.containsKey(RagEvalMain.key(KIND, model, RagEvalMain.sha256(t)))).toList();
        for (int from = 0; from < missing.size(); from += 32) {
            List<String> batch = missing.subList(from, Math.min(missing.size(), from + 32));
            List<float[]> vectors = ollamaEmbed(http, url, ollamaModel, batch);
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < batch.size(); i++) {
                String sha = RagEvalMain.sha256(batch.get(i));
                cache.put(RagEvalMain.key(KIND, model, sha), vectors.get(i));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("kind", KIND);
                row.put("model", model);
                row.put("sha", sha);
                row.put("vector", vectors.get(i));
                lines.append(RagEvalMain.JSON.writeValueAsString(row)).append('\n');
            }
            Files.writeString(RagEvalMain.CACHE, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }
}
