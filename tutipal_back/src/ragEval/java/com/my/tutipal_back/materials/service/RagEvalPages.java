package com.my.tutipal_back.materials.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.my.tutipal_back.ai.client.AiAccessHeaders;
import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;

/**
 * Page text of real material files, as production would index it: PDFBox text, plus the OCR text MaterialPageOcr
 * appends to sparse pages (docs/AI_WORKFLOW_CONTRACT.md 3.2). The result is the corpus for lecture-PDF evaluation,
 * so the "without OCR" and "with OCR" runs read the same pages and only the OCR column differs.
 * <pre>
 * pages --dir DIR --out DIR [--ocr-url URL --key K] [--force true]
 * </pre>
 * Paths with spaces: RAG_PAGES_DIR / RAG_PAGES_OUT / RAG_PAGES_OCR_URL / RAG_PAGES_KEY (RAG_PAGES_FORCE=true).
 * Without an OCR URL the ocr column stays empty. OCR uses the production defaults (min-letters 40, max-pages 200,
 * render-width 1400). One &lt;file&gt;.pages.jsonl per material, written when the file is finished, plus
 * &lt;file&gt;.pages.meta holding the identity it was made from (PDF sha256 + OCR settings). A file is skipped on the
 * next run only when that identity still matches, so a long OCR run can resume but a changed PDF, a run without OCR
 * or different settings are made again; --force remakes everything. Lines: {file, page, letters, pdfbox, ocr,
 * ocr_model, ocr_truncated}. The meta also records the OCR model; RAG_PAGES_OCR_MODEL (--ocr-model, e.g.
 * "ollama:qwen3.5:4b") makes a file count as up to date only when it was read by that model. A file whose OCR calls
 * did not line up with its sparse pages (a page failed to render) gets no meta, so it is made again next run. The output holds lecture text: keep it out of git.
 */
final class RagEvalPages {

    static final String SUFFIX = ".pages.jsonl";
    static final String META_SUFFIX = ".pages.meta";
    /** Production MaterialPageOcr defaults (application.yaml tutipal.materials.ocr). */
    static final int MAX_PAGES = 200;
    static final int RENDER_WIDTH = 1400;

    /** What a page file was made from; a different value means the file is stale. */
    static String identity(byte[] pdf, boolean ocr) {
        return "pdf-sha256=" + RagEvalMain.sha256(pdf) + ";ocr=" + (ocr ? "on" : "off") + ";min-letters="
                + RagEvalProfile.NEAR_EMPTY_LETTERS + ";max-pages=" + MAX_PAGES + ";render-width=" + RENDER_WIDTH;
    }

    /**
     * The page file can be reused: its meta's first line is this identity and, when a model is expected, the meta's
     * "model=" line names exactly that model (the model that answered every OCR call of the file).
     */
    static boolean upToDate(Path target, Path meta, String identity, String expectedModel) throws IOException {
        if (!Files.exists(target) || !Files.exists(meta)) {
            return false;
        }
        List<String> lines = Files.readAllLines(meta, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.getFirst().strip().equals(identity)) {
            return false;
        }
        return expectedModel.isBlank() || lines.stream().anyMatch(l -> l.strip().equals("model=" + expectedModel));
    }

    /** Meta file text: the identity, then the OCR model when every call was answered by one model. */
    static String meta(String identity, List<AiClient.OcrResult> results) {
        List<String> models = results.stream().map(AiClient.OcrResult::model).distinct().toList();
        return identity + "\n" + (models.size() == 1 ? "model=" + models.getFirst() + "\n" : "");
    }

    private RagEvalPages() {
    }

    static void run(Map<String, String> args) throws Exception {
        Path dir = Path.of(RagEvalProfile.option(args, "dir", "RAG_PAGES_DIR", null)).toAbsolutePath().normalize();
        Path out = Path.of(RagEvalProfile.option(args, "out", "RAG_PAGES_OUT", null)).toAbsolutePath().normalize();
        if (out.equals(dir)) {
            throw new IllegalArgumentException("--out must differ from --dir");
        }
        String url = RagEvalProfile.option(args, "ocr-url", "RAG_PAGES_OCR_URL", "");
        String key = RagEvalProfile.option(args, "key", "RAG_PAGES_KEY", "");
        boolean force = Boolean.parseBoolean(RagEvalProfile.option(args, "force", "RAG_PAGES_FORCE", "false"));
        String expectedModel = RagEvalProfile.option(args, "ocr-model", "RAG_PAGES_OCR_MODEL", "");
        Files.createDirectories(out);
        Recording ai = url.isBlank() ? null : new Recording(url, key);
        MaterialPageOcr ocr = ai == null ? null
                : new MaterialPageOcr(ai, new AiSlots(1, Duration.ofMinutes(10)), true,
                        RagEvalProfile.NEAR_EMPTY_LETTERS, MAX_PAGES, RENDER_WIDTH);
        MaterialTextExtractor extractor = new MaterialTextExtractor();
        List<Path> paths;
        try (Stream<Path> s = Files.list(dir)) {
            paths = s.filter(p -> RagEvalProfile.isMaterial(p.getFileName().toString())).sorted().toList();
        }
        for (Path p : paths) {
            String name = p.getFileName().toString();
            Path target = out.resolve(name + SUFFIX);
            Path meta = out.resolve(name + META_SUFFIX);
            byte[] data = Files.readAllBytes(p);
            String identity = identity(data, ocr != null);
            if (!force && upToDate(target, meta, identity, expectedModel)) {
                System.out.println("skip (up to date) " + name);
                continue;
            }
            long start = System.nanoTime();
            List<AiClient.Page> pages = extractor.extract(name, data);
            List<AiClient.Page> read = pages;
            if (ocr != null) {
                ai.results.clear();
                read = ocr.apply(name, data, pages);
            }
            Map<Integer, AiClient.OcrResult> byPage = ai == null ? Map.of() : pair(pages, ai.results);
            boolean misaligned = ai != null && byPage.isEmpty() && !ai.results.isEmpty();
            if (misaligned) {
                System.out.printf("  %s: OCR calls do not line up with sparse pages (a page failed to render); "
                        + "ocr_model left empty%n", name);
            }
            StringBuilder lines = new StringBuilder();
            int ocrPages = 0;
            for (int i = 0; i < pages.size(); i++) {
                String base = pages.get(i).text();
                String added = ocrPart(base, read.get(i).text());
                AiClient.OcrResult result = byPage.get(pages.get(i).page());
                if (!added.isEmpty()) {
                    ocrPages++;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("file", name);
                row.put("page", pages.get(i).page());
                row.put("letters", MaterialPageOcr.letters(base));
                row.put("pdfbox", base);
                row.put("ocr", added);
                row.put("ocr_model", result == null ? null : result.model());
                row.put("ocr_truncated", result != null && result.truncated());
                lines.append(RagEvalMain.JSON.writeValueAsString(row)).append('\n');
            }
            Path tmp = out.resolve(name + SUFFIX + ".tmp");
            Files.writeString(tmp, lines, StandardCharsets.UTF_8);
            Files.deleteIfExists(meta);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            if (!misaligned) {
                // No meta after a render failure: the next run makes this file again instead of reusing it.
                Files.writeString(meta, meta(identity, ai == null ? List.of() : ai.results), StandardCharsets.UTF_8);
            }
            System.out.printf("%-45s pages=%3d ocr=%3d %5.0fs%n", name, pages.size(), ocrPages,
                    (System.nanoTime() - start) / 1e9);
        }
        System.out.println("wrote " + out);
    }

    /**
     * OCR results by page. MaterialPageOcr calls OCR once per sparse page, in page order, for the first MAX_PAGES
     * sparse pages; pair the recorded results the same way. Empty when the counts differ (a page failed to render).
     */
    static Map<Integer, AiClient.OcrResult> pair(List<AiClient.Page> pages, List<AiClient.OcrResult> results) {
        List<Integer> sparse = pages.stream().filter(pg -> pg.page() != null
                && MaterialPageOcr.letters(pg.text()) < RagEvalProfile.NEAR_EMPTY_LETTERS)
                .map(AiClient.Page::page).limit(MAX_PAGES).toList();
        Map<Integer, AiClient.OcrResult> byPage = new LinkedHashMap<>();
        if (sparse.size() != results.size()) {
            return byPage;
        }
        for (int i = 0; i < sparse.size(); i++) {
            byPage.put(sparse.get(i), results.get(i));
        }
        return byPage;
    }

    /** The text MaterialPageOcr appended to a page ("" when it added nothing). */
    static String ocrPart(String base, String after) {
        String b = base.strip();
        if (after.equals(base)) {
            return "";
        }
        if (b.isEmpty()) {
            return after.strip();
        }
        String prefix = b + "\n\n";
        if (!after.startsWith(prefix)) {
            throw new IllegalStateException("unexpected OCR page shape");
        }
        return after.substring(prefix.length()).strip();
    }

    /** AiClient that remembers each OCR result in call order. */
    static final class Recording extends AiClient {

        final List<OcrResult> results = new ArrayList<>();

        Recording(String url, String key) {
            super(url, key, AiAccessHeaders.none(), RagEvalMain.JSON);
        }

        @Override
        public OcrResult ocr(byte[] image) {
            OcrResult r = super.ocr(image);
            results.add(r);
            return r;
        }
    }
}
