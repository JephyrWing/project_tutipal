package com.my.tutipal_back.rag.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * BM25 arithmetic is the eval harness's (RagEvalBm25.Index, docs/PT-86_RAG_EVAL.md 34절 6항): k1 1.2, b 0.75,
 * idf = ln(1 + (N - n + 0.5) / (n + 0.5)), distinct query terms, score &gt; 0 only, ties in document order.
 */
class Bm25Test {

    private static final double K1 = 1.2;
    private static final double B = 0.75;

    // N = 3, lengths 3 / 2 / 1, avgdl = 2
    private final Bm25 index = new Bm25(List.of(
            new Bm25.Doc(11, List.of("큐", "큐", "스택")),
            new Bm25.Doc(12, List.of("스택", "힙")),
            new Bm25.Doc(13, List.of("힙"))));

    private static double idf(int n, int docs) {
        return Math.log(1 + (docs - n + 0.5) / (n + 0.5));
    }

    private static double term(int f, int len, double avg, double idf) {
        return idf * f * (K1 + 1) / (f + K1 * (1 - B + B * len / avg));
    }

    @Test
    void scoresMatchTheEvalFormulaByHand() {
        List<Bm25.Scored> top = index.top(List.of("큐", "스택"), 20);

        double d11 = term(2, 3, 2, idf(1, 3)) + term(1, 3, 2, idf(2, 3));
        double d12 = term(1, 2, 2, idf(2, 3));
        assertThat(top).extracting(Bm25.Scored::id).containsExactly(11L, 12L);
        assertThat(top.get(0).score()).isCloseTo(d11, within(1e-12));
        assertThat(top.get(1).score()).isCloseTo(d12, within(1e-12));
    }

    @Test
    void repeatedQueryTermsCountOnce() {
        assertThat(index.top(List.of("큐", "큐", "큐"), 20)).isEqualTo(index.top(List.of("큐"), 20));
    }

    @Test
    void onlyPositiveScoresAreReturned() {
        assertThat(index.top(List.of("그래프"), 20)).isEmpty();
        assertThat(index.top(List.of(), 20)).isEmpty();
        assertThat(index.top(List.of("힙"), 20)).extracting(Bm25.Scored::id).containsExactlyInAnyOrder(12L, 13L);
    }

    @Test
    void tiesKeepDocumentOrderAndKLimits() {
        Bm25 same = new Bm25(List.of(
                new Bm25.Doc(5, List.of("트리")),
                new Bm25.Doc(3, List.of("트리")),
                new Bm25.Doc(9, List.of("트리")),
                new Bm25.Doc(1, List.of("기타"))));

        assertThat(same.top(List.of("트리"), 20)).extracting(Bm25.Scored::id).containsExactly(5L, 3L, 9L);
        assertThat(same.top(List.of("트리"), 2)).extracting(Bm25.Scored::id).containsExactly(5L, 3L);
        assertThat(same.top(List.of("트리"), 0)).isEmpty();
    }

    @Test
    void emptyIndexAndEmptyDocumentsAreSafe() {
        assertThat(new Bm25(List.of()).top(List.of("큐"), 20)).isEmpty();
        Bm25 blank = new Bm25(List.of(new Bm25.Doc(1, List.of()), new Bm25.Doc(2, List.of())));
        assertThat(blank.top(List.of("큐"), 20)).isEmpty();
        assertThat(blank.size()).isEqualTo(2);
    }

    @Test
    void shorterDocumentWinsForTheSameTermFrequency() {
        Bm25 lengths = new Bm25(List.of(
                new Bm25.Doc(1, List.of("정렬", "a", "b", "c", "d", "e")),
                new Bm25.Doc(2, List.of("정렬", "a")),
                new Bm25.Doc(3, List.of("x"))));

        assertThat(lengths.top(List.of("정렬"), 20)).extracting(Bm25.Scored::id).containsExactly(2L, 1L);
    }
}
