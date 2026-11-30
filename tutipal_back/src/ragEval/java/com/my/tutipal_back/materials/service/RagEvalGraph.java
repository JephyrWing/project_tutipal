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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.my.tutipal_back.rag.dto.RagHit;

import tools.jackson.databind.JsonNode;

/**
 * PT-86 graph retrieval for the harness (docs/PT-86_RAG_EVAL.md 18절). Not wired into Spring.
 * <ul>
 *   <li>Index: for every chunk of a chunker, a local Ollama model extracts entities and relations as JSON
 *       ({@code think=false}, temperature 0, fixed seed, {@code format=json}). A format error is retried once with
 *       seed + 1, then recorded as an empty extraction. Results are cached in build/rag-eval/graph/&lt;chunker&gt;.jsonl
 *       keyed by sha256(chunk content).</li>
 *   <li>Graph: per session only. Nodes are normalised entity names; a chunk is linked to its entities (including
 *       relation endpoints); relations give undirected edges between entities.</li>
 *   <li>Query: no model call. Entities of the session dictionary whose normalised name occurs in the normalised query
 *       are the matched entities. Chunk score = (matched entities in the chunk) + 0.5 x (1-hop neighbours of matched
 *       entities in the chunk, not themselves matched). Score &gt; 0, top 20, ties keep corpus order.</li>
 * </ul>
 */
final class RagEvalGraph {

    static final String DEFAULT_MODEL = "qwen3.5:4b";
    static final long SEED = 42;
    static final double HOP_DECAY = 0.5;
    static final int TOP = 20;
    static final int MIN_ENTITY_CHARS = 2;
    static final int MAX_ENTITIES = 30;
    static final int MAX_RELATIONS = 30;
    static final String PROMPT = """
            너는 수업 자료에서 지식 그래프를 만드는 도구다. 사용자가 보낸 자료 조각에서 핵심 개체와 개체 사이 관계를 뽑아라.
            - 개체: 개념, 용어, 알고리즘, 자료구조, 프로토콜, 시스템, 사람 이름. 자료에 나온 표기 그대로 쓴다. 최대 15개.
            - 관계: source와 target은 entities에 있는 개체 이름, relation은 둘 사이 관계를 나타내는 짧은 한국어 말. 최대 15개.
            - 자료에 없는 내용은 만들지 않는다. 설명 없이 아래 JSON 하나만 출력한다.
            {"entities": ["개체", "..."], "relations": [{"source": "개체1", "relation": "관계", "target": "개체2"}]}
            """;

    private static final Pattern PAREN = Pattern.compile("^(.*?)\\s*[(（](.+?)[)）]\\s*$");

    private RagEvalGraph() {
    }

    // ---- normalisation ----

    /** Lower case, letters and digits only (spaces and punctuation removed). Used for entity names and queries. */
    static String normText(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /**
     * Normalised forms of one entity name. "교착 상태(deadlock)" gives both "교착상태" and "deadlock" (simple
     * Korean/English rule: a trailing parenthesis is an alias). Forms shorter than 2 characters are dropped.
     */
    static List<String> normalize(String name) {
        if (name == null) {
            return List.of();
        }
        List<String> raw = new ArrayList<>();
        Matcher m = PAREN.matcher(name.strip());
        if (m.matches()) {
            raw.add(m.group(1));
            raw.add(m.group(2));
        } else {
            raw.add(name);
        }
        Set<String> out = new LinkedHashSet<>();
        for (String r : raw) {
            String n = normText(r);
            if (n.length() >= MIN_ENTITY_CHARS) {
                out.add(n);
            }
        }
        return List.copyOf(out);
    }

    // ---- extraction result ----

    record Extraction(String sha, List<String> entities, List<List<String>> relations, boolean ok, int attempts,
                      long ms, String error) {
    }

    /** Parsed model output, or null when the format is invalid (not a JSON object with an "entities" array). */
    record Parsed(List<String> entities, List<List<String>> relations) {
    }

    static Parsed parse(String content) {
        JsonNode root;
        try {
            root = RagEvalMain.JSON.readTree(content);
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null || !root.isObject() || !root.has("entities") || !root.get("entities").isArray()) {
            return null;
        }
        List<String> entities = new ArrayList<>();
        for (JsonNode e : root.get("entities")) {
            String name = e.isString() ? e.asString() : e.isObject() && e.has("name") ? e.get("name").asString() : null;
            if (name != null && !name.isBlank() && entities.size() < MAX_ENTITIES) {
                entities.add(name.strip());
            }
        }
        List<List<String>> relations = new ArrayList<>();
        JsonNode rels = root.get("relations");
        if (rels != null && rels.isArray()) {
            for (JsonNode r : rels) {
                List<String> triple = null;
                if (r.isArray() && r.size() == 3 && r.get(0).isString() && r.get(1).isString() && r.get(2).isString()) {
                    String a = r.get(0).asString();
                    String b = r.get(1).asString();
                    String c = r.get(2).asString();
                    // [entity, entity, relation] (seen in smoke output) -> [entity, relation, entity]
                    boolean swapped = entities.contains(b) && !entities.contains(c);
                    triple = swapped ? List.of(a, c, b) : List.of(a, b, c);
                } else if (r.isObject() && r.has("source") && r.has("target")) {
                    triple = List.of(r.get("source").asString(), r.has("relation") ? r.get("relation").asString() : "",
                            r.get("target").asString());
                }
                if (triple != null && relations.size() < MAX_RELATIONS) {
                    relations.add(triple);
                }
            }
        }
        return new Parsed(entities, relations);
    }

    static Path cacheFile(String chunker) {
        return RagEvalMain.OUT.resolve("graph").resolve(chunker + ".jsonl");
    }

    static Map<String, Extraction> loadCache(Path file) throws IOException {
        Map<String, Extraction> out = new LinkedHashMap<>();
        if (!Files.exists(file)) {
            return out;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode n = RagEvalMain.JSON.readTree(line);
            List<String> entities = new ArrayList<>();
            n.get("entities").forEach(e -> entities.add(e.asString()));
            List<List<String>> relations = new ArrayList<>();
            n.get("relations").forEach(r -> relations.add(List.of(r.get(0).asString(), r.get(1).asString(),
                    r.get(2).asString())));
            out.put(n.get("sha").asString(), new Extraction(n.get("sha").asString(), entities, relations,
                    n.get("ok").asBoolean(), n.get("attempts").asInt(), n.get("ms").asLong(),
                    n.get("error").isNull() ? null : n.get("error").asString()));
        }
        return out;
    }

    // ---- graph per session ----

    static final class Graph {
        private final List<RagEvalMain.EvalChunk> docs;
        private final List<Set<String>> entitiesOfChunk = new ArrayList<>();
        private final Map<String, Set<String>> neighbors = new HashMap<>();
        private final Set<String> dictionary = new TreeSet<>();

        /** {@code extraction} maps a chunk content to its extraction (null or failed = no entities). */
        Graph(List<RagEvalMain.EvalChunk> docs, Function<String, Extraction> extraction) {
            this.docs = List.copyOf(docs);
            for (RagEvalMain.EvalChunk d : this.docs) {
                Extraction x = extraction.apply(d.content());
                Set<String> ents = new LinkedHashSet<>();
                if (x != null) {
                    x.entities().forEach(e -> ents.addAll(normalize(e)));
                    for (List<String> r : x.relations()) {
                        List<String> s = normalize(r.get(0));
                        List<String> t = normalize(r.get(2));
                        ents.addAll(s);
                        ents.addAll(t);
                        for (String a : s) {
                            for (String b : t) {
                                if (!a.equals(b)) {
                                    neighbors.computeIfAbsent(a, k -> new LinkedHashSet<>()).add(b);
                                    neighbors.computeIfAbsent(b, k -> new LinkedHashSet<>()).add(a);
                                }
                            }
                        }
                    }
                }
                entitiesOfChunk.add(ents);
                dictionary.addAll(ents);
            }
        }

        int nodes() {
            return dictionary.size();
        }

        int edges() {
            return neighbors.values().stream().mapToInt(Set::size).sum() / 2;
        }

        /** Dictionary entities whose normalised name occurs in the normalised query. */
        Set<String> match(String query) {
            String q = normText(query);
            Set<String> out = new TreeSet<>();
            for (String e : dictionary) {
                if (q.contains(e)) {
                    out.add(e);
                }
            }
            return out;
        }

        double score(Set<String> matched, Set<String> hop, int index) {
            Set<String> ents = entitiesOfChunk.get(index);
            long direct = ents.stream().filter(matched::contains).count();
            long near = ents.stream().filter(hop::contains).count();
            return direct + HOP_DECAY * near;
        }

        /** 1-hop neighbours of the matched entities that are not matched themselves. */
        Set<String> hop(Set<String> matched) {
            Set<String> out = new TreeSet<>();
            for (String m : matched) {
                out.addAll(neighbors.getOrDefault(m, Set.of()));
            }
            out.removeAll(matched);
            return out;
        }

        List<RagHit> top(String query, int k) {
            Set<String> matched = match(query);
            if (matched.isEmpty()) {
                return List.of();
            }
            Set<String> hop = hop(matched);
            record Scored(int index, double score) {
            }
            List<Scored> scored = new ArrayList<>();
            for (int i = 0; i < docs.size(); i++) {
                double s = score(matched, hop, i);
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

    // ---- extraction command ----

    /**
     * graph-extract --chunker C [--model qwen3.5:4b] [--base-url http://127.0.0.1:11434] [--limit N]: extracts every
     * chunk not yet cached (resumable), appending one line per chunk, then writes &lt;chunker&gt;-stats.json.
     */
    static void extract(Map<String, String> args) throws Exception {
        String chunker = args.getOrDefault("chunker", Chunker.CHAR_V1);
        String model = args.getOrDefault("model", DEFAULT_MODEL);
        String base = args.getOrDefault("base-url", "http://127.0.0.1:11434");
        int limit = Integer.parseInt(args.getOrDefault("limit", String.valueOf(Integer.MAX_VALUE)));
        Path file = cacheFile(chunker);
        Files.createDirectories(file.getParent());
        Map<String, Extraction> cache = loadCache(file);
        List<RagEvalMain.EvalChunk> chunks = RagEvalMain.chunks(RagEvalMain.corpus(), chunker);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        int done = 0;
        for (RagEvalMain.EvalChunk c : chunks) {
            String sha = RagEvalMain.sha256(c.content());
            if (cache.containsKey(sha) || done >= limit) {
                continue;
            }
            Extraction x = extractOne(http, base, model, sha, c.content());
            cache.put(sha, x);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sha", sha);
            row.put("session", c.session());
            row.put("file", c.filename());
            row.put("page", c.page());
            row.put("model", model);
            row.put("entities", x.entities());
            row.put("relations", x.relations());
            row.put("ok", x.ok());
            row.put("attempts", x.attempts());
            row.put("ms", x.ms());
            row.put("error", x.error());
            Files.writeString(file, RagEvalMain.JSON.writeValueAsString(row) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            done++;
            System.out.printf("GRAPH %s %d/%d ok=%s attempts=%d ms=%d entities=%d relations=%d%n", chunker,
                    cache.size(), chunks.size(), x.ok(), x.attempts(), x.ms(), x.entities().size(),
                    x.relations().size());
        }
        Map<String, Object> stats = stats(chunker, model, chunks, cache);
        Files.writeString(file.resolveSibling(chunker + "-stats.json"),
                RagEvalMain.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(stats));
        System.out.println("GRAPHSTATS " + RagEvalMain.JSON.writeValueAsString(stats));
    }

    private static Extraction extractOne(HttpClient http, String base, String model, String sha, String text) {
        long started = System.nanoTime();
        String lastError = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String content = chat(http, base, model, text, SEED + attempt - 1);
                Parsed p = parse(content);
                if (p != null) {
                    return new Extraction(sha, p.entities(), p.relations(), true, attempt,
                            (System.nanoTime() - started) / 1_000_000, null);
                }
                lastError = "invalid_format";
            } catch (IOException | RuntimeException e) {
                lastError = e.getClass().getSimpleName();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastError = "interrupted";
                break;
            }
        }
        return new Extraction(sha, List.of(), List.of(), false, 2, (System.nanoTime() - started) / 1_000_000,
                lastError);
    }

    private static String chat(HttpClient http, String base, String model, String text, long seed)
            throws IOException, InterruptedException {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("temperature", 0);
        options.put("seed", seed);
        options.put("num_ctx", 4096);
        options.put("num_predict", 1024);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("stream", false);
        body.put("think", false);
        body.put("format", "json");
        body.put("options", options);
        body.put("messages", List.of(Map.of("role", "system", "content", PROMPT),
                Map.of("role", "user", "content", text)));
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/chat"))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(RagEvalMain.JSON.writeValueAsString(body)))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) {
            throw new IOException("http_" + res.statusCode());
        }
        return RagEvalMain.JSON.readTree(res.body()).path("message").path("content").asString();
    }

    static Map<String, Object> stats(String chunker, String model, List<RagEvalMain.EvalChunk> chunks,
                                     Map<String, Extraction> cache) {
        int ok = 0;
        int retried = 0;
        int failed = 0;
        int empty = 0;
        int missing = 0;
        long totalMs = 0;
        List<Double> ms = new ArrayList<>();
        Map<String, Object> bySession = new LinkedHashMap<>();
        for (String session : List.of("session-a", "session-b")) {
            List<RagEvalMain.EvalChunk> docs = chunks.stream().filter(c -> c.session().equals(session)).toList();
            Graph g = new Graph(docs, content -> cache.get(RagEvalMain.sha256(content)));
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("chunks", docs.size());
            s.put("nodes", g.nodes());
            s.put("edges", g.edges());
            bySession.put(session, s);
        }
        Map<String, String> errors = new LinkedHashMap<>();
        for (RagEvalMain.EvalChunk c : chunks) {
            Extraction x = cache.get(RagEvalMain.sha256(c.content()));
            if (x == null) {
                missing++;
                continue;
            }
            totalMs += x.ms();
            ms.add((double) x.ms());
            if (x.ok()) {
                ok++;
                retried += x.attempts() > 1 ? 1 : 0;
                empty += x.entities().isEmpty() && x.relations().isEmpty() ? 1 : 0;
            } else {
                failed++;
                errors.merge(x.error() == null ? "unknown" : x.error(), "1", (a, b) ->
                        String.valueOf(Integer.parseInt(a) + 1));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chunker", chunker);
        out.put("model", model);
        out.put("chunks", chunks.size());
        out.put("missing", missing);
        out.put("ok", ok);
        out.put("ok_after_retry", retried);
        out.put("failed", failed);
        out.put("failure_rate", RagEvalMain.round(chunks.isEmpty() ? 0 : (double) failed / chunks.size(), 4));
        out.put("failure_kinds", errors);
        out.put("ok_but_empty", empty);
        out.put("total_s", RagEvalMain.round(totalMs / 1000.0, 1));
        out.put("per_chunk_mean_s", RagEvalMain.round(ms.isEmpty() ? 0 : totalMs / 1000.0 / ms.size(), 2));
        out.put("per_chunk_p50_s", RagEvalMain.round(ms.isEmpty() ? 0 : RagEvalMain.percentile(ms, 50) / 1000, 2));
        out.put("per_chunk_p95_s", RagEvalMain.round(ms.isEmpty() ? 0 : RagEvalMain.percentile(ms, 95) / 1000, 2));
        out.put("graph", bySession);
        out.put("written_at", OffsetDateTime.now().toString());
        return out;
    }
}
