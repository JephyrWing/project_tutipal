package com.my.tutipal_back.materials.service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;

/**
 * Lecture-PDF evaluation set (real class slides; docs/RAG_LECTURE_EVAL.md). The set and the page corpus hold lecture
 * text, so they live outside git; this class only checks them and reports what is in them.
 * <pre>
 * lecture-check --queries FILE --pages DIR     (or RAG_LECTURE_QUERIES / RAG_PAGES_OUT)
 * </pre>
 * A query line: {id, split: dev|sealed, file, query, gold: [{page, keys: [..]}], type}. gold [] = not answerable from
 * the material. A gold entry is met by a chunk of that file and page that contains every key (whitespace and case
 * ignored). Whether a query needs OCR is derived here, never hand-labelled: it needs OCR when no gold entry has all
 * its keys in the PDFBox text of its page.
 */
final class RagEvalLecture {

    static final Set<String> SPLITS = Set.of("dev", "sealed");
    static final Set<String> TYPES = Set.of("term", "paraphrase", "code", "multi-slide", "concept", "unanswerable");

    record Page(String file, int page, String pdfbox, String ocr) {
    }

    record Gold(int page, List<String> keys) {
    }

    record Query(String id, String split, String file, String text, List<Gold> gold, String type) {
        boolean answerable() {
            return !gold.isEmpty();
        }
    }

    private RagEvalLecture() {
    }

    /** Lowercased, every whitespace removed: OCR and PDFBox space Hangul differently ("인공 신경망" / "인공신경망"). */
    static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    static boolean containsAll(String text, List<String> keys) {
        String t = norm(text);
        return keys.stream().allMatch(k -> t.contains(norm(k)));
    }

    static Map<String, Map<Integer, Page>> pages(Path dir) throws Exception {
        Map<String, Map<Integer, Page>> out = new TreeMap<>();
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.getFileName().toString().endsWith(RagEvalPages.SUFFIX)).sorted().toList();
        }
        for (Path f : files) {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode n = RagEvalMain.JSON.readTree(line);
                Page p = new Page(n.get("file").asString(), n.get("page").asInt(), n.get("pdfbox").asString(),
                        n.get("ocr").asString());
                out.computeIfAbsent(p.file(), k -> new TreeMap<>()).put(p.page(), p);
            }
        }
        return out;
    }

    static List<Query> queries(Path file) throws Exception {
        List<Query> out = new ArrayList<>();
        int lineNo = 0;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            lineNo++;
            if (line.isBlank()) {
                continue;
            }
            JsonNode n = RagEvalMain.JSON.readTree(line);
            String id = text(n, "id", lineNo);
            String split = text(n, "split", lineNo);
            String material = text(n, "file", lineNo);
            String query = text(n, "query", lineNo);
            String type = text(n, "type", lineNo);
            JsonNode goldNode = n.get("gold");
            if (goldNode == null || !goldNode.isArray()) {
                // A missing gold must not read as "not answerable": every line states gold explicitly.
                throw new IllegalArgumentException("line " + lineNo + ": gold must be an array ([] = not answerable)");
            }
            List<Gold> gold = new ArrayList<>();
            for (JsonNode g : goldNode) {
                JsonNode page = g.get("page");
                JsonNode keyNodes = g.get("keys");
                if (page == null || !page.isInt() || keyNodes == null || !keyNodes.isArray()) {
                    throw new IllegalArgumentException("line " + lineNo + ": each gold needs an integer page and a keys array");
                }
                List<String> keys = new ArrayList<>();
                for (JsonNode k : keyNodes) {
                    if (!k.isString()) {
                        throw new IllegalArgumentException("line " + lineNo + ": keys must be strings");
                    }
                    keys.add(k.asString());
                }
                gold.add(new Gold(page.asInt(), keys));
            }
            out.add(new Query(id, split, material, query, gold, type));
        }
        return out;
    }

    private static String text(JsonNode n, String field, int lineNo) {
        JsonNode v = n.get(field);
        if (v == null || !v.isString() || v.asString().isBlank()) {
            throw new IllegalArgumentException("line " + lineNo + ": missing " + field);
        }
        return v.asString();
    }

    /** Problems that make a query unusable; empty when the set is sound. */
    static List<String> problems(List<Query> queries, Map<String, Map<Integer, Page>> pages) {
        List<String> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> texts = new HashSet<>();
        for (Query q : queries) {
            String at = q.id() + ": ";
            if (!ids.add(q.id())) {
                out.add(at + "duplicate id");
            }
            if (!texts.add(norm(q.text()))) {
                out.add(at + "duplicate query text");
            }
            if (!SPLITS.contains(q.split())) {
                out.add(at + "split must be dev or sealed");
            }
            if (!TYPES.contains(q.type())) {
                out.add(at + "unknown type " + q.type());
            }
            if (q.answerable() == "unanswerable".equals(q.type())) {
                out.add(at + "type unanswerable exactly when gold is empty");
            }
            Map<Integer, Page> doc = pages.get(q.file());
            if (doc == null) {
                out.add(at + "file not in the page corpus");
                continue;
            }
            for (Gold g : q.gold()) {
                Page p = doc.get(g.page());
                if (p == null) {
                    out.add(at + "page " + g.page() + " not in " + q.file());
                } else if (g.keys().isEmpty() || g.keys().stream().anyMatch(k -> norm(k).length() < 2)) {
                    out.add(at + "page " + g.page() + ": every gold needs keys of 2+ characters");
                } else if (!containsAll(p.pdfbox() + "\n" + p.ocr(), g.keys())) {
                    out.add(at + "page " + g.page() + ": keys not all on the page " + g.keys());
                }
            }
        }
        return out;
    }

    /** True when some gold entry is met by PDFBox text alone (the query is answerable without OCR). */
    static boolean withoutOcr(Query q, Map<Integer, Page> doc) {
        return q.gold().stream().anyMatch(g -> doc.get(g.page()) != null
                && containsAll(doc.get(g.page()).pdfbox(), g.keys()));
    }

    static void check(Map<String, String> args) throws Exception {
        Path queriesFile = Path.of(RagEvalProfile.option(args, "queries", "RAG_LECTURE_QUERIES", null));
        Path pagesDir = Path.of(RagEvalProfile.option(args, "pages", "RAG_PAGES_OUT", null));
        List<Query> queries = queries(queriesFile);
        Map<String, Map<Integer, Page>> pages = pages(pagesDir);
        List<String> problems = problems(queries, pages);
        problems.forEach(p -> System.out.println("PROBLEM " + p));
        Map<String, Object> report = report(queries, pages);
        System.out.println(RagEvalMain.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        if (!problems.isEmpty()) {
            throw new IllegalStateException(problems.size() + " problem(s) in " + queriesFile.getFileName());
        }
    }

    static Map<String, Object> report(List<Query> queries, Map<String, Map<Integer, Page>> pages) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queries", queries.size());
        Map<String, Integer> bySplit = new TreeMap<>();
        Map<String, Integer> byType = new TreeMap<>();
        Map<String, Integer> byFile = new TreeMap<>();
        int answerable = 0;
        int needOcr = 0;
        int keysInQuery = 0;
        Map<String, Integer> needOcrBySplit = new HashMap<>();
        for (Query q : queries) {
            bySplit.merge(q.split(), 1, Integer::sum);
            byType.merge(q.type(), 1, Integer::sum);
            byFile.merge(q.file(), 1, Integer::sum);
            if (!q.answerable()) {
                continue;
            }
            answerable++;
            Map<Integer, Page> doc = pages.getOrDefault(q.file(), Map.of());
            if (!withoutOcr(q, doc)) {
                needOcr++;
                needOcrBySplit.merge(q.split(), 1, Integer::sum);
            }
            // Lexical shortcut: every key of the first gold already written in the question.
            if (containsAll(q.text(), q.gold().getFirst().keys())) {
                keysInQuery++;
            }
        }
        out.put("answerable", answerable);
        out.put("unanswerable", queries.size() - answerable);
        out.put("need_ocr", needOcr);
        out.put("need_ocr_by_split", new TreeMap<>(needOcrBySplit));
        out.put("all_keys_in_question", keysInQuery);
        out.put("by_split", bySplit);
        out.put("by_type", byType);
        out.put("by_file", byFile);
        return out;
    }
}
