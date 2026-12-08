package com.my.tutipal_back.materials.service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.my.tutipal_back.ai.client.AiClient;

/**
 * What the production extraction + chunking does to real material files (for designing PDF preprocessing).
 * <pre>
 * profile --dir DIR [--out DIR]   every .pdf/.md/.txt in DIR (not recursive)
 * </pre>
 * -PevalArgs is split on spaces, so a folder with spaces goes in RAG_PROFILE_DIR / RAG_PROFILE_OUT instead. The
 * output folder must differ from the input folder; page dumps end in ".extracted.txt" and are never read as material.
 * Per file: pages, characters per page, near-empty pages, lines repeated across pages (header/footer candidates),
 * and the chunks char800-v1 / section-v1 would store. Writes a JSON summary and the extracted text per page to
 * build/rag-eval/profile so the pages can be read. Reads only local files; nothing leaves the machine.
 */
final class RagEvalProfile {

    /** A page with fewer letters than this (digits, spaces and punctuation not counted) is "near-empty". */
    static final int NEAR_EMPTY_LETTERS = 40;
    /** A line on at least this share of pages (and at least 3 pages) is a header/footer candidate. */
    static final double REPEAT_SHARE = 0.2;
    private static final Pattern LETTER = Pattern.compile("[\\p{L}]");
    private static final Pattern PAGE_NUMBER = Pattern.compile("^\\s*\\d{1,4}\\s*$");

    private RagEvalProfile() {
    }

    static void run(Map<String, String> args) throws Exception {
        Path dir = Path.of(option(args, "dir", "RAG_PROFILE_DIR", null)).toAbsolutePath().normalize();
        Path out = Path.of(option(args, "out", "RAG_PROFILE_OUT", RagEvalMain.OUT.resolve("profile").toString()))
                .toAbsolutePath().normalize();
        if (out.equals(dir)) {
            throw new IllegalArgumentException("--out must differ from --dir (page dumps would be read as material)");
        }
        Files.createDirectories(out);
        // Nothing from an earlier run (summary or page dumps) may look like this run's result, even if this run fails.
        Files.deleteIfExists(out.resolve("profile.json"));
        try (Stream<Path> old = Files.list(out)) {
            for (Path p : old.filter(p -> p.getFileName().toString().endsWith(DUMP_SUFFIX)).toList()) {
                Files.delete(p);
            }
        }
        MaterialTextExtractor extractor = new MaterialTextExtractor();
        List<Map<String, Object>> files = new ArrayList<>();
        List<Path> paths;
        try (Stream<Path> s = Files.list(dir)) {
            paths = s.filter(p -> isMaterial(p.getFileName().toString())).sorted().toList();
        }
        for (Path p : paths) {
            String name = p.getFileName().toString();
            List<AiClient.Page> pages = extractor.extract(name, Files.readAllBytes(p));
            Map<String, Object> row = profile(name, pages);
            files.add(row);
            StringBuilder dump = new StringBuilder();
            for (AiClient.Page page : pages) {
                dump.append("===== page ").append(page.page()).append(" (").append(letters(page.text())).append(" letters)\n")
                        .append(page.text()).append('\n');
            }
            Files.writeString(out.resolve(name + DUMP_SUFFIX), dump, StandardCharsets.UTF_8);
            System.out.printf("%-40s pages=%3d nearEmpty=%3d letters/page p50=%4d chunks char800=%3d (short<100: %3d) section=%3d repeated=%d%n",
                    name, pages.size(), (int) row.get("near_empty_pages"), (int) row.get("letters_per_page_p50"),
                    (int) row.get("char800_chunks"), (int) row.get("char800_short_chunks"), (int) row.get("section_chunks"),
                    ((List<?>) row.get("repeated_lines")).size());
        }
        Files.writeString(out.resolve("profile.json"),
                RagEvalMain.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("files", files)));
        System.out.println("wrote " + out);
    }

    static final String DUMP_SUFFIX = ".extracted.txt";

    /** .pdf/.md/.txt, but never one of this command's own page dumps. */
    static boolean isMaterial(String filename) {
        String n = filename.toLowerCase(java.util.Locale.ROOT);
        return (n.endsWith(".pdf") || n.endsWith(".md") || n.endsWith(".txt")) && !n.endsWith(DUMP_SUFFIX);
    }

    /** --name, else the environment variable, else the fallback; a null fallback means required. */
    static String option(Map<String, String> args, String name, String env, String fallback) {
        String value = args.containsKey(name) ? args.get(name) : System.getenv(env);
        if (value == null || value.isBlank()) {
            if (fallback == null) {
                throw new IllegalArgumentException("--" + name + " or " + env + " required");
            }
            return fallback;
        }
        return value;
    }

    static int letters(String text) {
        return (int) LETTER.matcher(text).results().count();
    }

    static Map<String, Object> profile(String name, List<AiClient.Page> pages) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("file", name);
        row.put("pages", pages.size());
        List<Integer> letterCounts = pages.stream().map(p -> letters(p.text())).toList();
        List<Integer> nearEmpty = new ArrayList<>();
        for (AiClient.Page p : pages) {
            if (letters(p.text()) < NEAR_EMPTY_LETTERS) {
                nearEmpty.add(p.page());
            }
        }
        row.put("near_empty_pages", nearEmpty.size());
        row.put("near_empty_page_numbers", nearEmpty);
        List<Integer> sorted = letterCounts.stream().sorted().toList();
        row.put("letters_per_page_p50", sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2));
        row.put("letters_total", letterCounts.stream().mapToInt(Integer::intValue).sum());
        row.put("page_number_only_lines", pages.stream()
                .mapToLong(p -> p.text().lines().filter(l -> PAGE_NUMBER.matcher(l).matches()).count()).sum());
        row.put("repeated_lines", repeatedLines(pages));

        List<Integer> charLens = new ArrayList<>();
        for (AiClient.Page p : pages) {
            Chunker.split(p.text(), 800, 100).forEach(c -> charLens.add(c.length()));
        }
        row.put("char800_chunks", charLens.size());
        row.put("char800_short_chunks", (int) charLens.stream().filter(l -> l < 100).count());
        row.put("char800_len_p10_p50_p90", pcts(charLens));
        List<Integer> sectionLens = Chunker.split(pages).stream().map(c -> c.content().length()).toList();
        row.put("section_chunks", sectionLens.size());
        row.put("section_len_p10_p50_p90", pcts(sectionLens));
        return row;
    }

    /** Lines (trimmed, 2+ letters) found on many pages, most frequent first: header/footer/title-bar candidates. */
    static List<Map<String, Object>> repeatedLines(List<AiClient.Page> pages) {
        Map<String, Integer> counts = new HashMap<>();
        for (AiClient.Page p : pages) {
            Set<String> seen = new HashSet<>();
            p.text().lines().map(String::strip).filter(l -> letters(l) >= 2).forEach(seen::add);
            seen.forEach(l -> counts.merge(l, 1, Integer::sum));
        }
        int min = Math.max(3, (int) Math.ceil(pages.size() * REPEAT_SHARE));
        List<Map<String, Object>> out = new ArrayList<>();
        counts.entrySet().stream().filter(e -> e.getValue() >= min)
                .sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> out.add(Map.of("line", e.getKey(), "pages", e.getValue())));
        return out;
    }

    private static List<Integer> pcts(List<Integer> v) {
        if (v.isEmpty()) {
            return List.of();
        }
        List<Integer> s = v.stream().sorted().toList();
        return List.of(s.get(s.size() / 10), s.get(s.size() / 2), s.get(Math.min(s.size() - 1, s.size() * 9 / 10)));
    }
}
