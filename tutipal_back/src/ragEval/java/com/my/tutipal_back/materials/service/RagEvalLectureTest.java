package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.my.tutipal_back.ai.client.AiClient;

/** Lecture query set checks (RagEvalLecture) and the OCR column of the page corpus (RagEvalPages). */
class RagEvalLectureTest {

    private static final String FILE = "04.pdf";

    @TempDir
    Path dir;

    private Map<String, Map<Integer, RagEvalLecture.Page>> corpus() throws Exception {
        Path pages = dir.resolve("pages");
        Files.createDirectories(pages);
        Files.writeString(pages.resolve(FILE + RagEvalPages.SUFFIX), String.join("\n",
                "{\"file\":\"04.pdf\",\"page\":7,\"letters\":20,\"pdfbox\":\"7\\n1.4 인공신경망의구조 (1/2)\","
                        + "\"ocr\":\"은닉층이 여러 개로 구성된 인공 신경망을 다층신경망(MLP)이라고 함\",\"ocr_model\":\"m\","
                        + "\"ocr_truncated\":false}",
                "{\"file\":\"04.pdf\",\"page\":8,\"letters\":90,\"pdfbox\":\"활성화 함수 ReLU는 음수를 0으로 만든다\","
                        + "\"ocr\":\"\",\"ocr_model\":null,\"ocr_truncated\":false}", ""), StandardCharsets.UTF_8);
        Files.writeString(pages.resolve("notes.txt"), "not a page file");
        return RagEvalLecture.pages(pages);
    }

    private List<RagEvalLecture.Query> queries(String... lines) throws Exception {
        Path f = dir.resolve("q.jsonl");
        Files.writeString(f, String.join("\n", lines), StandardCharsets.UTF_8);
        return RagEvalLecture.queries(f);
    }

    private static String q(String id, String split, String text, String gold, String type) {
        return "{\"id\":\"" + id + "\",\"split\":\"" + split + "\",\"file\":\"" + FILE + "\",\"query\":\"" + text
                + "\",\"gold\":" + gold + ",\"type\":\"" + type + "\"}";
    }

    @Test
    void soundSetHasNoProblemsAndOcrNeedIsDerivedFromThePageText() throws Exception {
        var pages = corpus();
        var queries = queries(
                q("L-1", "dev", "은닉층 많은 신경망 이름?", "[{\"page\":7,\"keys\":[\"다층 신경망\",\"mlp\"]}]", "term"),
                q("L-2", "sealed", "음수를 없애는 함수는?", "[{\"page\":8,\"keys\":[\"ReLU\"]}]", "paraphrase"),
                q("L-3", "sealed", "트랜스포머 논문 저자는?", "[]", "unanswerable"));

        assertThat(RagEvalLecture.problems(queries, pages)).isEmpty();
        assertThat(RagEvalLecture.withoutOcr(queries.get(0), pages.get(FILE))).isFalse();   // keys only in OCR text
        assertThat(RagEvalLecture.withoutOcr(queries.get(1), pages.get(FILE))).isTrue();
        Map<String, Object> report = RagEvalLecture.report(queries, pages);
        assertThat(report).containsEntry("answerable", 2).containsEntry("unanswerable", 1).containsEntry("need_ocr", 1)
                .containsEntry("all_keys_in_question", 0);
    }

    @Test
    void everyKindOfBrokenQueryIsReported() throws Exception {
        var pages = corpus();
        var queries = queries(
                q("L-1", "dev", "a?", "[{\"page\":7,\"keys\":[\"합성곱\"]}]", "term"),         // key not on page
                q("L-1", "dev", "b?", "[{\"page\":99,\"keys\":[\"ReLU\"]}]", "term"),        // dup id, no page
                q("L-3", "test", "c?", "[{\"page\":8,\"keys\":[\"R\"]}]", "guess"),          // split, type, short key
                q("L-4", "dev", "d?", "[]", "term"),                                         // empty gold not unanswerable
                q("L-5", "dev", "A?", "[]", "unanswerable"),                                 // duplicate text (case)
                "{\"id\":\"L-6\",\"split\":\"dev\",\"file\":\"none.pdf\",\"query\":\"e?\",\"gold\":[],\"type\":\"unanswerable\"}");

        assertThat(RagEvalLecture.problems(queries, pages)).anySatisfy(p -> assertThat(p).contains("keys not all"))
                .anySatisfy(p -> assertThat(p).contains("duplicate id"))
                .anySatisfy(p -> assertThat(p).contains("page 99 not in"))
                .anySatisfy(p -> assertThat(p).contains("split must be"))
                .anySatisfy(p -> assertThat(p).contains("unknown type"))
                .anySatisfy(p -> assertThat(p).contains("2+ characters"))
                .anySatisfy(p -> assertThat(p).contains("unanswerable exactly"))
                .anySatisfy(p -> assertThat(p).contains("duplicate query text"))
                .anySatisfy(p -> assertThat(p).contains("file not in"));
    }

    @Test
    void missingFieldNamesTheLine() {
        assertThatThrownBy(() -> queries("", "{\"id\":\"L-1\",\"split\":\"dev\"}"))
                .hasMessageContaining("line 2").hasMessageContaining("file");
    }

    @Test
    void goldMustBeExplicitAndWellFormed() {
        String base = "{\"id\":\"L-1\",\"split\":\"dev\",\"file\":\"04.pdf\",\"query\":\"q?\",\"type\":\"unanswerable\"";
        assertThatThrownBy(() -> queries(base + "}")).hasMessageContaining("line 1").hasMessageContaining("gold");
        assertThatThrownBy(() -> queries(base + ",\"gold\":{}}")).hasMessageContaining("gold must be an array");
        assertThatThrownBy(() -> queries(base + ",\"gold\":[{\"page\":\"7\",\"keys\":[\"a\"]}]}"))
                .hasMessageContaining("integer page");
        assertThatThrownBy(() -> queries(base + ",\"gold\":[{\"page\":7,\"keys\":[1]}]}"))
                .hasMessageContaining("keys must be strings");
    }

    @Test
    void pageFileIsReusedOnlyForTheSamePdfAndSettings() throws Exception {
        byte[] pdf = {1, 2, 3};
        String withOcr = RagEvalPages.identity(pdf, true);
        assertThat(withOcr).contains("ocr=on").contains("max-pages=200").contains("render-width=1400");
        assertThat(RagEvalPages.identity(pdf, false)).isNotEqualTo(withOcr);
        assertThat(RagEvalPages.identity(new byte[] {1, 2, 4}, true)).isNotEqualTo(withOcr);

        Path target = dir.resolve("a.pdf" + RagEvalPages.SUFFIX);
        Path meta = dir.resolve("a.pdf" + RagEvalPages.META_SUFFIX);
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "")).isFalse();            // nothing yet
        Files.writeString(target, "{}\n");
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "")).isFalse();            // made before identities
        Files.writeString(meta, withOcr + "\n");
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "")).isTrue();
        assertThat(RagEvalPages.upToDate(target, meta, RagEvalPages.identity(pdf, false), "")).isFalse();
        // A meta without a model line is reusable only when no model is asked for.
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "ollama:qwen3.5:4b")).isFalse();

        String text = RagEvalPages.meta(withOcr, List.of(new AiClient.OcrResult("ollama:qwen3.5:4b", "a", false),
                new AiClient.OcrResult("ollama:qwen3.5:4b", "b", false)));
        assertThat(text).isEqualTo(withOcr + "\nmodel=ollama:qwen3.5:4b\n");
        Files.writeString(meta, text);
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "ollama:qwen3.5:4b")).isTrue();
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "ollama:gemma3:4b")).isFalse();
        assertThat(RagEvalPages.upToDate(target, meta, withOcr, "")).isTrue();
        // Mixed models (or none) record no model line.
        assertThat(RagEvalPages.meta(withOcr, List.of(new AiClient.OcrResult("ollama:a", "x", false),
                new AiClient.OcrResult("ollama:b", "y", false)))).isEqualTo(withOcr + "\n");
        assertThat(RagEvalPages.meta(withOcr, List.of())).isEqualTo(withOcr + "\n");
    }

    @Test
    void ocrResultsPairWithTheFirst200SparsePagesLikeMaterialPageOcr() {
        List<AiClient.Page> pages = new ArrayList<>();
        pages.add(new AiClient.Page(1, "본문이 충분히 있는 쪽이라 OCR 대상이 아닙니다. ".repeat(3)));
        for (int p = 2; p <= 202; p++) {
            pages.add(new AiClient.Page(p, "제목"));                                   // 201 sparse pages
        }
        List<AiClient.OcrResult> results = new ArrayList<>();
        for (int i = 0; i < RagEvalPages.MAX_PAGES; i++) {
            results.add(new AiClient.OcrResult("ollama:m", "t" + i, i == 5));
        }

        Map<Integer, AiClient.OcrResult> byPage = RagEvalPages.pair(pages, results);

        assertThat(byPage).hasSize(200).doesNotContainKeys(1, 202);
        assertThat(byPage.get(2).text()).isEqualTo("t0");
        assertThat(byPage.get(7).truncated()).isTrue();
        assertThat(RagEvalPages.pair(pages, results.subList(0, 199))).isEmpty();     // a page failed to render
    }

    @Test
    void normIgnoresSpacingAndCase() {
        assertThat(RagEvalLecture.containsAll("인공 신경망 DNN", List.of("인공신경망", "dnn"))).isTrue();
        assertThat(RagEvalLecture.containsAll("인공 신경망", List.of("신경망", "CNN"))).isFalse();
    }

    @Test
    void ocrPartIsWhatMaterialPageOcrAppended() {
        assertThat(RagEvalPages.ocrPart("제목", "제목")).isEmpty();
        assertThat(RagEvalPages.ocrPart("  ", "그림 글")).isEqualTo("그림 글");
        assertThat(RagEvalPages.ocrPart("7\n제목 ", "7\n제목\n\n그림 글")).isEqualTo("그림 글");
        assertThatThrownBy(() -> RagEvalPages.ocrPart("제목", "다른 글")).isInstanceOf(IllegalStateException.class);
    }
}
