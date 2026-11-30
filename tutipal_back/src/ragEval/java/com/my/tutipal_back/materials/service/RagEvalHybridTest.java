package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.repository.InMemoryRagSearchRepository;

/**
 * PT-86 hybrid-rrf row (docs/PT-86_RAG_EVAL.md 14절) on a tiny fake corpus: char-bigram BM25 scores, RRF(k=60)
 * merging, and the cosine 0.5 filter / empty gate.
 */
class RagEvalHybridTest {

    private static RagEvalMain.EvalChunk chunk(long session, String file, String content) {
        return new RagEvalMain.EvalChunk(session == 1 ? "session-a" : "session-b", session, file, null, content);
    }

    private static RagHit hit(String file, double similarity) {
        return new RagHit(file, null, "content of " + file, similarity);
    }

    // ---- BM25 ----

    @Test
    void bigramsIgnoreWhitespaceAndCase() {
        assertThat(RagEvalBm25.bigrams("Ab c")).containsExactly("ab", "bc");
        assertThat(RagEvalBm25.bigrams("해시 테이블")).containsExactly("해시", "시테", "테이", "이블");
        assertThat(RagEvalBm25.bigrams("a")).isEmpty();
    }

    @Test
    void bm25ScoreMatchesTheFormulaByHand() {
        // d0 bigrams: ab, bc (len 2); d1: xy, yz, za (len 3); d2: ab, bx (len 2). avg = 7/3. N = 3.
        RagEvalBm25.Index index = new RagEvalBm25.Index(List.of(
                chunk(1, "d0", "abc"), chunk(1, "d1", "xyza"), chunk(1, "d2", "abx")));

        // query "ab": df(ab) = 2 -> idf = ln(1 + (3 - 2 + 0.5) / (2 + 0.5)) = ln(1.6)
        double idf = Math.log(1.6);
        double norm = 1.2 * (1 - 0.75 + 0.75 * 2 / (7.0 / 3));
        double expected = idf * 1 * 2.2 / (1 + norm);
        assertThat(index.score("ab", 0)).isCloseTo(expected, within(1e-12));
        assertThat(index.score("ab", 2)).isCloseTo(expected, within(1e-12));   // same tf and length
        assertThat(index.score("ab", 1)).isZero();
    }

    @Test
    void rareTermsOutrankCommonOnesAndZeroScoresAreDropped() {
        RagEvalBm25.Index index = new RagEvalBm25.Index(List.of(
                chunk(1, "common", "해시 함수"), chunk(1, "rare", "쿠쿠 해싱"), chunk(1, "other", "교착 상태"),
                chunk(1, "common2", "해시 값")));

        List<RagHit> top = index.top("쿠쿠 해시", 20);

        assertThat(top).extracting(RagHit::filename).first().isEqualTo("rare");   // 쿠쿠 occurs once
        assertThat(top).extracting(RagHit::filename).doesNotContain("other");     // no shared bigram
        assertThat(top).allSatisfy(h -> assertThat(h.similarity()).isPositive());
    }

    @Test
    void topIsCappedAndTiesKeepCorpusOrder() {
        RagEvalBm25.Index index = new RagEvalBm25.Index(List.of(
                chunk(1, "a", "같은 문장"), chunk(1, "b", "같은 문장"), chunk(1, "c", "같은 문장")));

        assertThat(index.top("같은", 2)).extracting(RagHit::filename).containsExactly("a", "b");
    }

    // ---- RRF ----

    @Test
    void rrfSumsReciprocalRanksWithK60() {
        List<RagHit> cosine = List.of(hit("x", 0.9), hit("y", 0.8));
        List<RagHit> bm25 = List.of(hit("z", 7), hit("y", 5));

        List<RagHit> fused = RagEvalBm25.rrf(cosine, bm25, 60);

        // y: 1/62 + 1/62 = 0.03226 > x: 1/61 = 0.01639 = z: 1/61 (tie -> cosine list first)
        assertThat(fused).extracting(RagHit::filename).containsExactly("y", "x", "z");
        assertThat(fused.getFirst().similarity()).isEqualTo(0.8);   // first-seen instance (the cosine one)
    }

    @Test
    void rrfDeduplicatesByFilePageAndContent() {
        RagHit p1 = new RagHit("doc.pdf", 1, "same text", 0.7);
        RagHit p2 = new RagHit("doc.pdf", 2, "same text", 0.6);

        assertThat(RagEvalBm25.rrf(List.of(p1, p2), List.of(p2, p1), 60)).hasSize(2);
    }

    // ---- fusion rule (cosine 0.5 filter, gate) ----

    @Test
    void noCosineHitAtOrAboveHalfMeansEmptyEvenWithBm25Hits() {
        List<RagHit> fused = RagEvalHybrid.fuse(List.of(hit("x", 0.49), hit("y", 0.3)),
                List.of(hit("x", 9), hit("z", 4)), Map.of());

        assertThat(fused).isEmpty();   // tutor path's "no evidence -> general answer", like the cosine row
    }

    @Test
    void subHalfCosineHitsLeaveTheCosineListButBm25CanStillBringThemIn() {
        Map<String, Double> cos = new HashMap<>();
        cos.put(RagEvalBm25.key(hit("x", 0)), 0.8);
        cos.put(RagEvalBm25.key(hit("w", 0)), 0.45);
        cos.put(RagEvalBm25.key(hit("z", 0)), 0.2);

        List<RagHit> fused = RagEvalHybrid.fuse(List.of(hit("x", 0.8), hit("w", 0.45)),
                List.of(hit("z", 9), hit("w", 6), hit("x", 1)), cos);

        // x: 1/61 + 1/63; z: 1/61; w: 1/62 (from BM25 only - its cosine 0.45 kept it out of the cosine list)
        assertThat(fused).extracting(RagHit::filename).containsExactly("x", "z", "w");
        assertThat(fused).extracting(RagHit::similarity).containsExactly(0.8, 0.2, 0.45);   // cosine, not BM25
    }

    @Test
    void searcherStaysInsideTheSessionAndReturnsAtMostTheLimit() {
        String model = "test:emb:2";
        InMemoryRagSearchRepository repo = new InMemoryRagSearchRepository();
        List<RagEvalMain.EvalChunk> chunks = List.of(
                chunk(1, "a1", "해시 테이블 충돌"), chunk(1, "a2", "교착 상태 조건"), chunk(1, "a3", "해시 함수 설계"),
                chunk(2, "b1", "해시 인덱스 구조"), chunk(2, "b2", "정규화 단계"));
        float[][] vectors = {{1, 0}, {0, 1}, {0.9f, 0.1f}, {1, 0}, {0, 1}};
        for (int i = 0; i < chunks.size(); i++) {
            RagEvalMain.EvalChunk c = chunks.get(i);
            repo.add(new InMemoryRagSearchRepository.Row(c.sessionId(), true, c.filename(), c.page(), c.content(),
                    model, vectors[i]));
        }
        Map<String, float[]> cache = new HashMap<>();
        cache.put(RagEvalMain.key(RagEvalMain.QUERY_KIND, model, RagEvalMain.sha256("해시 충돌")), new float[] {1, 0});
        AiClient ai = RagEvalMain.cachedAi(model, cache);

        RagEvalHybrid hybrid = new RagEvalHybrid(ai, repo, model, chunks);
        List<RagHit> all = hybrid.search(1L, " 해시 충돌 ", 40);

        // a1 tops both lists; a3 is 2nd on both; a2 (cosine 0, no shared bigram) is on neither; b1 is session 2
        assertThat(all).extracting(RagHit::filename).containsExactly("a1", "a3");
        assertThat(hybrid.search(1L, "해시 충돌", 3)).hasSizeLessThanOrEqualTo(3);
        assertThat(hybrid.search(1L, "  ", 3)).isEmpty();
        assertThat(hybrid.search(3L, "해시 충돌", 3)).isEmpty();   // session without chunks
    }
}
