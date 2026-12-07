package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AiClient;

/** lecture-eval: production page text with/without OCR, the hit rule, ranking and the aggregate numbers. */
class RagEvalLectureSweepTest {

    private static final RagEvalLecture.Page IMAGE_PAGE = new RagEvalLecture.Page("a.pdf", 7, "7\n1.4 구조 (1/2) ",
            "은닉층이 여러 개면 다층신경망(MLP)이라고 함");
    private static final RagEvalLecture.Query Q = new RagEvalLecture.Query("L-1", "dev", "a.pdf", "q?",
            List.of(new RagEvalLecture.Gold(7, List.of("다층신경망", "MLP"))), "term");

    @Test
    void ocrTextIsAppendedLikeMaterialPageOcr() {
        assertThat(RagEvalLectureSweep.page(IMAGE_PAGE, false).text()).isEqualTo("7\n1.4 구조 (1/2) ");
        assertThat(RagEvalLectureSweep.page(IMAGE_PAGE, true).text())
                .isEqualTo("7\n1.4 구조 (1/2)\n\n은닉층이 여러 개면 다층신경망(MLP)이라고 함");
        var blank = new RagEvalLecture.Page("a.pdf", 8, " ", "그림 글");
        assertThat(RagEvalLectureSweep.page(blank, true).text()).isEqualTo("그림 글");
        var noOcr = new RagEvalLecture.Page("a.pdf", 9, "본문 그대로 ", "");
        assertThat(RagEvalLectureSweep.page(noOcr, true).text()).isEqualTo("본문 그대로 ");
    }

    @Test
    void chunksFollowTheProductionChunkers() {
        List<AiClient.Page> pages = List.of(RagEvalLectureSweep.page(IMAGE_PAGE, true));
        assertThat(RagEvalLectureSweep.chunks("a.pdf", pages, Chunker.CHAR_V1))
                .extracting(RagEvalLectureSweep.Chunk::page).containsOnly(7);
        assertThat(RagEvalLectureSweep.chunks("a.pdf", List.of(RagEvalLectureSweep.page(IMAGE_PAGE, false)),
                Chunker.CHAR_V1)).isEmpty();                     // title-only page: under 20 chars, dropped
    }

    @Test
    void hitNeedsFilePageAndEveryKey() {
        assertThat(RagEvalLectureSweep.hit(new RagEvalLectureSweep.Chunk("a.pdf", 7, "다층 신경망 MLP"), Q)).isTrue();
        assertThat(RagEvalLectureSweep.hit(new RagEvalLectureSweep.Chunk("a.pdf", 7, "1.4 구조 (1/2)"), Q)).isFalse();
        assertThat(RagEvalLectureSweep.hit(new RagEvalLectureSweep.Chunk("a.pdf", 8, "다층신경망 MLP"), Q)).isFalse();
        assertThat(RagEvalLectureSweep.hit(new RagEvalLectureSweep.Chunk("b.pdf", 7, "다층신경망 MLP"), Q)).isFalse();
        // slide-v1 chunks hold the slides they merged; a dropped page in between is not one of them
        assertThat(RagEvalLectureSweep.hit(new RagEvalLectureSweep.Chunk("a.pdf", 6, List.of(6, 7), "다층신경망 MLP"), Q))
                .isTrue();
        assertThat(RagEvalLectureSweep.hit(new RagEvalLectureSweep.Chunk("a.pdf", 6, List.of(6, 8), "다층신경망 MLP"), Q))
                .isFalse();
    }

    @Test
    void slideChunksCarryTheirPageRangeAndTheEvalVariantLimit() {
        List<AiClient.Page> pages = List.of(new AiClient.Page(7, "1. 구조 (1/2)\n" + "가".repeat(600)),
                new AiClient.Page(8, "1. 구조 (2/2)\n" + "나".repeat(600)));
        assertThat(RagEvalLectureSweep.chunks("a.pdf", pages, Chunker.SLIDE_V1))
                .extracting(RagEvalLectureSweep.Chunk::pages).containsExactly(List.of(7), List.of(8));
        assertThat(RagEvalLectureSweep.chunks("a.pdf", pages, RagEvalLectureSweep.SLIDE_1500))
                .extracting(RagEvalLectureSweep.Chunk::pages).containsExactly(List.of(7, 8));
    }

    @Test
    void slideLimitsByVariantName() {
        assertThat(RagEvalLectureSweep.slideLimit(Chunker.SLIDE_V1)).isEqualTo(SlideChunker.MAX_CHARS);
        assertThat(RagEvalLectureSweep.slideLimit("slide-v1@700")).isEqualTo(700);
        assertThat(RagEvalLectureSweep.slideLimit("slide-v1@max")).isGreaterThan(1_000_000);
        // no limit: a whole run of the same heading is one chunk, however long
        List<AiClient.Page> run = List.of(new AiClient.Page(1, "1. 구조 (1/3)\n" + "가".repeat(2000)),
                new AiClient.Page(2, "1. 구조 (2/3)\n" + "나".repeat(2000)),
                new AiClient.Page(3, "1. 구조 (3/3)\n" + "다".repeat(2000)));
        assertThat(RagEvalLectureSweep.chunks("a.pdf", run, "slide-v1@max"))
                .extracting(RagEvalLectureSweep.Chunk::pages).containsExactly(List.of(1, 2, 3));
        assertThat(RagEvalLectureSweep.CHUNKERS).contains("slide-v1@500", "slide-v1", "slide-v1@max");
    }

    @Test
    void rankAndSimilarityOfTheFirstHit() {
        List<RagEvalLectureSweep.Chunk> pool = List.of(
                new RagEvalLectureSweep.Chunk("a.pdf", 7, "1.4 구조"),           // closest, but only the title
                new RagEvalLectureSweep.Chunk("a.pdf", 7, "다층신경망 MLP"),
                new RagEvalLectureSweep.Chunk("a.pdf", 3, "다른 내용"));
        float[] q = {1, 0};
        List<float[]> vectors = List.of(new float[] {1, 0.1f}, new float[] {1, 0.6f}, new float[] {0, 1});

        RagEvalLectureSweep.Outcome o = RagEvalLectureSweep.evaluate(Q, true, q, pool, vectors);

        assertThat(o.rank()).isEqualTo(2);
        assertThat(o.top1()).isGreaterThan(o.hitSim()).isGreaterThan(0.85);
    }

    @Test
    void aggregateSplitsOcrOnlyAndCountsRejections() {
        List<RagEvalLectureSweep.Outcome> outcomes = List.of(
                new RagEvalLectureSweep.Outcome("1", true, true, 1, 0.8, 0.8),
                new RagEvalLectureSweep.Outcome("2", true, true, 0, 0.6, 0),
                new RagEvalLectureSweep.Outcome("3", true, false, 3, 0.7, 0.45),   // in top 3 but under 0.5
                new RagEvalLectureSweep.Outcome("4", false, false, 0, 0.42, 0),
                new RagEvalLectureSweep.Outcome("5", false, false, 0, 0.55, 0));

        Map<String, Object> row = RagEvalLectureSweep.aggregate(outcomes);

        assertThat(row).containsEntry("answerable", 3).containsEntry("recall@1", 0.333).containsEntry("recall@3", 0.667)
                .containsEntry("operational@3", 0.333).containsEntry("mrr@10", 0.444)
                .containsEntry("ocr_only_n", 2).containsEntry("ocr_only_recall@3", 0.5)
                .containsEntry("text_n", 1).containsEntry("text_recall@3", 1.0)
                .containsEntry("unanswerable", 2).containsEntry("unanswerable_rejected", 1L);
    }
}
