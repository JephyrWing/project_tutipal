package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AiClient;

/** Chunk/top-k sweep (docs/RAG_CHUNK_TOPK_SWEEP.md): hit rules, ranking, and the per-setting chunking. */
class RagEvalSweepTest {

    private static final String MODEL = "test-model";

    private static RagEvalMain.EvalChunk chunk(String file, Integer page, String content) {
        return new RagEvalMain.EvalChunk("session-a", 1, file, page, content);
    }

    private static List<RagEvalMain.Gold> gold(String file, Integer page, String anchor) {
        return List.of(new RagEvalMain.Gold("session-a/" + file, page, anchor));
    }

    @Test
    void strictHitNeedsTheWholeAnchorInTheSameFileAndPage() {
        var g = gold("a.md", null, "분리 체이닝에서 최상의 성능은 1에서 3 사이이다.");
        assertThat(RagEvalSweep.hit(chunk("a.md", null, "앞 문장. 분리 체이닝에서\n최상의 성능은 1에서 3 사이이다. 뒤"), g, false)).isTrue();
        assertThat(RagEvalSweep.hit(chunk("b.md", null, "분리 체이닝에서 최상의 성능은 1에서 3 사이이다."), g, false)).isFalse();
        var paged = gold("a.pdf", 2, "교착 상태의 네 가지 조건");
        assertThat(RagEvalSweep.hit(chunk("a.pdf", 3, "교착 상태의 네 가지 조건"), paged, false)).isFalse();
    }

    @Test
    void lenientHitAcceptsAnAnchorCutByAChunkBoundary() {
        String anchor = "0123456789";   // 60% = 6 characters
        var g = gold("a.md", null, anchor);
        RagEvalMain.EvalChunk head = chunk("a.md", null, "앞부분 012345");
        RagEvalMain.EvalChunk tail = chunk("a.md", null, "456789 뒷부분");
        RagEvalMain.EvalChunk tooShort = chunk("a.md", null, "앞부분 01234");
        assertThat(RagEvalSweep.hit(head, g, false)).isFalse();
        assertThat(RagEvalSweep.hit(head, g, true)).isTrue();
        assertThat(RagEvalSweep.hit(tail, g, true)).isTrue();
        assertThat(RagEvalSweep.hit(tooShort, g, true)).isFalse();
    }

    @Test
    void evaluateRanksWithinTheSessionAndCountsPromptCharacters() {
        Map<String, float[]> cache = new HashMap<>();
        RagEvalMain.Query q = new RagEvalMain.Query("q1", "session-a", "질문", gold("a.md", null, "정답"), "");
        cache.put(RagEvalMain.key(RagEvalMain.QUERY_KIND, MODEL, RagEvalMain.sha256("질문")), new float[] {1, 0});
        RagEvalMain.EvalChunk near = chunk("a.md", null, "x".repeat(2000));          // best, no anchor, cut to 1500
        RagEvalMain.EvalChunk answer = chunk("a.md", null, "여기에 정답이 있다");
        RagEvalMain.EvalChunk otherSession = new RagEvalMain.EvalChunk("session-b", 2, "a.md", null, "정답 정답");
        put(cache, near, 1, 0.1f);
        put(cache, answer, 0.6f, 0.8f);
        put(cache, otherSession, 1, 0);

        RagEvalSweep.Outcome o = RagEvalSweep.evaluate(new RagEvalSweep.Q("dev", q), List.of(near, answer, otherSession),
                MODEL, cache);

        assertThat(o.strictRank()).isEqualTo(2);
        assertThat(o.strictSim()).isCloseTo(0.6, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(o.charsAt()[1]).isEqualTo(1500);
        assertThat(o.charsAt()[2]).isEqualTo(1500 + answer.content().length());
        assertThat(o.charsAt()[3]).isEqualTo(o.charsAt()[2]);   // only two chunks in session-a
        assertThat(o.metricsAgree()).isTrue();
        // floor 0.7: the 0.6 answer chunk is dropped before it reaches the prompt
        assertThat(RagEvalSweep.floorChars(o, 3, 0.7)).isEqualTo(1500);
        assertThat(RagEvalSweep.floorChars(o, 3, 0.5)).isEqualTo(o.charsAt()[2]);
    }

    @Test
    void charSettingsUseTheirOwnSizeAndOverlap() {
        String para = "가".repeat(30);
        String text = String.join("\n\n", para, para, para, para);
        RagEvalMain.Doc doc = new RagEvalMain.Doc("session-a", 1, "a.md", List.of(new AiClient.Page(null, text)));
        var small = RagEvalSweep.chunks(List.of(doc), new RagEvalSweep.Cfg("c40", Chunker.CHAR_V1, 40, 0));
        var big = RagEvalSweep.chunks(List.of(doc), new RagEvalSweep.Cfg("c200", Chunker.CHAR_V1, 200, 0));
        var overlapped = RagEvalSweep.chunks(List.of(doc), new RagEvalSweep.Cfg("c40o10", Chunker.CHAR_V1, 40, 10));
        assertThat(small).hasSize(4);
        assertThat(big).hasSize(1);
        // the last 10 characters of the previous chunk ("가" x 8 + the paragraph break) are carried over
        assertThat(overlapped.get(1).content()).startsWith("가".repeat(8) + "\n\n" + "가");
        assertThat(overlapped.get(1).content().length()).isGreaterThan(small.get(1).content().length());
    }

    private static void put(Map<String, float[]> cache, RagEvalMain.EvalChunk c, float x, float y) {
        cache.put(RagEvalMain.key(RagEvalSweep.KIND, MODEL, RagEvalMain.sha256(c.content())), new float[] {x, y});
    }
}
