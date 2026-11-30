package com.my.tutipal_back.materials.service;

import java.io.IOException;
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

import com.my.tutipal_back.ai.client.AiClient;

/**
 * Static checks of a query file against the corpus, before a set is frozen (no embeddings, no network):
 * <ul>
 *   <li>ids are unique, and an id shared with a reference set (dev, sealed v1, sealed v2) is only allowed for the
 *       identical query carried over unchanged (still checked against the corpus, only exempt from the duplicate check);</li>
 *   <li>session is session-a/b, every gold file lives in that session's folder and exists;</li>
 *   <li>PDF gold has a page within the document, non-PDF gold has none;</li>
 *   <li>the whitespace-normalised anchor ({@link RagEvalMain#norm}, the rule {@link RagEvalMain#matches} uses) occurs
 *       verbatim in the text {@link MaterialTextExtractor} returns for that file (and page);</li>
 *   <li>note carries a known type, and "type=noanswer" if and only if gold is empty;</li>
 *   <li>a new query is not a near-duplicate of another query (same normalised string, or character-bigram Dice
 *       similarity at or above the threshold).</li>
 * </ul>
 * Informational only (never a failure): the longest run of characters a query copies from its own anchor.
 */
final class RagEvalGoldCheck {

    static final double DEFAULT_DUPLICATE_THRESHOLD = 0.6;
    static final Set<String> TYPES = Set.of("term", "paraphrase", "fact", "multi", "noanswer");
    static final List<String> REFERENCE_SPLITS = List.of("dev", "sealed", "sealed-v2");

    private RagEvalGoldCheck() {
    }

    record Report(List<String> errors, List<String> info) {
        boolean ok() {
            return errors.isEmpty();
        }
    }

    /**
     * check-gold (--set v1|v2|v3 | --file NAME) [--threshold 0.6]: validates the query file against the corpus and
     * the reference sets; exits non-zero (exception) on any error.
     */
    static void run(Map<String, String> args) throws IOException {
        String file = args.containsKey("file") ? args.get("file")
                : RagEvalMain.SealedSet.of(args.get("set")).queriesFile();
        double threshold = Double.parseDouble(args.getOrDefault("threshold", String.valueOf(DEFAULT_DUPLICATE_THRESHOLD)));
        List<RagEvalMain.Query> queries = RagEvalMain.parseQueries(RagEvalMain.ROOT.resolve(file));
        List<RagEvalMain.Query> references = references(file);
        Report report = check(queries, RagEvalMain.corpus(), references, threshold);
        report.info().forEach(line -> System.out.println("INFO " + line));
        report.errors().forEach(line -> System.out.println("ERROR " + line));
        long answerable = queries.stream().filter(RagEvalMain.Query::answerable).count();
        System.out.printf("CHECK-GOLD %s queries=%d answerable=%d noanswer=%d errors=%d%n", file, queries.size(),
                answerable, queries.size() - answerable, report.errors().size());
        if (!report.ok()) {
            throw new IllegalStateException("check-gold failed for " + file + ": " + report.errors().size() + " error(s)");
        }
    }

    /**
     * Sets a query file is compared with. v1 and v2 were frozen against dev only (v2 deliberately rewrote two v1
     * queries under the same ids), so they keep dev as their only reference; any newer file (v3, --file candidates)
     * is compared with dev, v1 and v2.
     */
    static List<RagEvalMain.Query> references(String file) throws IOException {
        List<String> splits = file.equals(RagEvalMain.SealedSet.V1.queriesFile())
                || file.equals(RagEvalMain.SealedSet.V2.queriesFile()) ? List.of("dev") : REFERENCE_SPLITS;
        List<RagEvalMain.Query> out = new ArrayList<>();
        for (String split : splits) {
            if (!file.equals("queries-" + split + ".jsonl")) {
                out.addAll(RagEvalMain.queries(split));
            }
        }
        return out;
    }

    /** extract [--out DIR]: writes the extractor's text per file/page so queries can be written against it. */
    static void extract(Map<String, String> args) throws IOException {
        Path out = Path.of(args.getOrDefault("out", RagEvalMain.OUT.resolve("extract").toString()));
        Files.createDirectories(out);
        for (RagEvalMain.Doc doc : RagEvalMain.corpus()) {
            StringBuilder text = new StringBuilder();
            for (AiClient.Page page : doc.pages()) {
                text.append("<<<PAGE ").append(page.page()).append(">>>\n").append(page.text()).append('\n');
            }
            Files.writeString(out.resolve(doc.filename() + ".txt"), text, StandardCharsets.UTF_8);
        }
        System.out.println("EXTRACT " + out.toAbsolutePath());
    }

    static Report check(List<RagEvalMain.Query> queries, List<RagEvalMain.Doc> corpus,
                        List<RagEvalMain.Query> references, double threshold) {
        List<String> errors = new ArrayList<>();
        List<String> info = new ArrayList<>();
        Map<String, RagEvalMain.Doc> docs = new HashMap<>();
        for (RagEvalMain.Doc d : corpus) {
            docs.put(d.session() + "/" + d.filename(), d);
        }
        Map<String, List<RagEvalMain.Query>> referenceById = new HashMap<>();
        references.forEach(r -> referenceById.computeIfAbsent(r.id(), k -> new ArrayList<>()).add(r));

        Set<String> seen = new HashSet<>();
        List<RagEvalMain.Query> fresh = new ArrayList<>();
        for (RagEvalMain.Query q : queries) {
            if (!seen.add(q.id())) {
                errors.add(q.id() + ": duplicate id");
            }
            checkOne(q, docs, errors, info);   // every line, carried-over ones included (anchor, page, gold rules)
            List<RagEvalMain.Query> sameId = referenceById.get(q.id());
            if (sameId != null) {
                if (!sameId.contains(q)) {
                    errors.add(q.id() + ": id already used by a different reference query");
                }
                continue;   // carried over unchanged from a reference set: not a new question, so no duplicate check
            }
            fresh.add(q);
        }
        duplicates(fresh, references, threshold, errors);
        return new Report(errors, info);
    }

    private static void checkOne(RagEvalMain.Query q, Map<String, RagEvalMain.Doc> docs, List<String> errors,
                                 List<String> info) {
        String id = q.id();
        if (!q.session().equals("session-a") && !q.session().equals("session-b")) {
            errors.add(id + ": unknown session " + q.session());
        }
        if (q.text().isBlank()) {
            errors.add(id + ": empty query");
        }
        String type = type(q.note());
        if (type == null || !TYPES.contains(type)) {
            errors.add(id + ": note needs type=" + TYPES + " (got \"" + q.note() + "\")");
        }
        if ("noanswer".equals(type) != q.gold().isEmpty()) {
            errors.add(id + ": type=noanswer must have empty gold and every other type at least one gold");
        }
        if ("multi".equals(type) && q.gold().size() < 2) {
            errors.add(id + ": type=multi needs two or more gold entries");
        }
        for (RagEvalMain.Gold g : q.gold()) {
            RagEvalMain.Doc doc = docs.get(g.file());
            if (!g.file().startsWith(q.session() + "/")) {
                errors.add(id + ": gold file " + g.file() + " is outside " + q.session());
                continue;
            }
            if (doc == null) {
                errors.add(id + ": gold file " + g.file() + " not in corpus");
                continue;
            }
            boolean pdf = g.file().toLowerCase(Locale.ROOT).endsWith(".pdf");
            if (pdf && (g.page() == null || g.page() < 1 || g.page() > doc.pages().size())) {
                errors.add(id + ": PDF gold needs a page in 1.." + doc.pages().size() + " (got " + g.page() + ")");
                continue;
            }
            if (!pdf && g.page() != null) {
                errors.add(id + ": non-PDF gold must have page null (got " + g.page() + ")");
                continue;
            }
            String anchor = RagEvalMain.norm(g.anchor());
            if (anchor.isEmpty()) {
                errors.add(id + ": empty anchor");
                continue;
            }
            String text = RagEvalMain.norm(doc.pages().get(pdf ? g.page() - 1 : 0).text());
            if (!text.contains(anchor)) {
                errors.add(id + ": anchor not found verbatim in " + g.file() + (pdf ? " p" + g.page() : "")
                        + where(doc, anchor));
            }
            info.add(id + ": longest run copied from anchor = " + longestCommonRun(compact(q.text()), compact(anchor))
                    + " chars");
        }
    }

    /** For a PDF anchor on the wrong page, names the page(s) where it does occur. */
    private static String where(RagEvalMain.Doc doc, String anchor) {
        List<Integer> pages = new ArrayList<>();
        for (AiClient.Page p : doc.pages()) {
            if (p.page() != null && RagEvalMain.norm(p.text()).contains(anchor)) {
                pages.add(p.page());
            }
        }
        return pages.isEmpty() ? "" : " (found on page " + pages + ")";
    }

    private static void duplicates(List<RagEvalMain.Query> fresh, List<RagEvalMain.Query> references,
                                   double threshold, List<String> errors) {
        Map<String, String> others = new LinkedHashMap<>();   // every distinct reference text (v1 and v2 sealed-02)
        references.forEach(r -> others.putIfAbsent(r.text(), r.id()));
        for (int i = 0; i < fresh.size(); i++) {
            RagEvalMain.Query q = fresh.get(i);
            String a = compact(q.text());
            List<Map.Entry<String, String>> pool = new ArrayList<>();
            others.forEach((text, id) -> pool.add(Map.entry(id, text)));
            for (int j = 0; j < i; j++) {
                pool.add(Map.entry(fresh.get(j).id(), fresh.get(j).text()));
            }
            for (Map.Entry<String, String> other : pool) {
                String b = compact(other.getValue());
                if (a.equals(b)) {
                    errors.add(q.id() + ": same normalised text as " + other.getKey());
                } else {
                    double dice = dice(a, b);
                    if (dice >= threshold) {
                        errors.add(String.format(Locale.ROOT, "%s: near-duplicate of %s (bigram Dice %.2f >= %.2f)",
                                q.id(), other.getKey(), dice, threshold));
                    }
                }
            }
        }
    }

    static String type(String note) {
        for (String part : note.split(";")) {
            if (part.startsWith("type=")) {
                return part.substring("type=".length());
            }
        }
        return null;
    }

    /** Lower-cased, letters and digits only (whitespace and punctuation dropped). */
    static String compact(String s) {
        StringBuilder out = new StringBuilder();
        s.toLowerCase(Locale.ROOT).codePoints().filter(Character::isLetterOrDigit).forEach(out::appendCodePoint);
        return out.toString();
    }

    /** Dice coefficient over character-bigram multisets. */
    static double dice(String a, String b) {
        if (a.length() < 2 || b.length() < 2) {
            return a.equals(b) ? 1 : 0;
        }
        Map<String, Integer> grams = new HashMap<>();
        for (int i = 0; i + 1 < a.length(); i++) {
            grams.merge(a.substring(i, i + 2), 1, Integer::sum);
        }
        int common = 0;
        for (int i = 0; i + 1 < b.length(); i++) {
            String g = b.substring(i, i + 2);
            Integer left = grams.get(g);
            if (left != null && left > 0) {
                common++;
                grams.put(g, left - 1);
            }
        }
        return 2.0 * common / ((a.length() - 1) + (b.length() - 1));
    }

    static int longestCommonRun(String a, String b) {
        int best = 0;
        int[] prev = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    best = Math.max(best, cur[j]);
                }
            }
            prev = cur;
        }
        return best;
    }
}
