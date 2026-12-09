package com.my.tutipal_back.rag.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.rag.dto.RagHit;

/** 5-slot packing budget (docs/PT-86_RAG_EVAL.md 28절 4항): at most 5 items, 1,500 chars each, 5,300 total. */
class RagContextPackerTest {

    private static RagHit hit(int i, String content) {
        return new RagHit("f" + i + ".pdf", i, content, 0.9 - i * 0.01);
    }

    private static int total(List<RagHit> hits) {
        return hits.stream().mapToInt(h -> h.content().length()).sum();
    }

    @Test
    void fiveChar800ChunksFitWholeLikeTheEval() {
        List<RagHit> hits = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            hits.add(hit(i, "가".repeat(800)));
        }

        List<RagHit> packed = RagContextPacker.pack(hits);

        assertThat(packed).hasSize(5).extracting(RagHit::filename)
                .containsExactly("f1.pdf", "f2.pdf", "f3.pdf", "f4.pdf", "f5.pdf");
        assertThat(packed).allMatch(h -> h.content().length() == 800);
        assertThat(total(packed)).isEqualTo(4000);
    }

    @Test
    void itemsAreCutTo1500AndTheTotalStaysWithin5300() {
        List<RagHit> hits = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            hits.add(hit(i, "나".repeat(2000)));
        }

        List<RagHit> packed = RagContextPacker.pack(hits);

        // 1500 + 1500 + 1500 = 4500, then 800 left -> fourth item cut to 800, nothing left for the fifth
        assertThat(packed).extracting(h -> h.content().length()).containsExactly(1500, 1500, 1500, 800);
        assertThat(total(packed)).isEqualTo(RagContextPacker.MAX_TOTAL_CHARS);
    }

    @Test
    void aTailShorterThanTheMinimumIsNotPacked() {
        List<RagHit> hits = List.of(hit(1, "a".repeat(1500)), hit(2, "b".repeat(1500)), hit(3, "c".repeat(1500)),
                hit(4, "d".repeat(700)), hit(5, "e".repeat(1000)));

        List<RagHit> packed = RagContextPacker.pack(hits);

        // 5200 used, 100 left (< 200): stop instead of a 100-char fragment
        assertThat(packed).hasSize(4);
        assertThat(total(packed)).isEqualTo(5200);
    }

    @Test
    void blankItemsUseNoSlotAndMetadataIsKept() {
        List<RagHit> packed = RagContextPacker.pack(List.of(hit(1, "  "), hit(2, "자료"), hit(3, ""),
                new RagHit("x.pdf", null, "본문", 0.61)));

        assertThat(packed).containsExactly(hit(2, "자료"), new RagHit("x.pdf", null, "본문", 0.61));
        assertThat(RagContextPacker.pack(List.of())).isEmpty();
    }

    @Test
    void cutsNeverSplitASurrogatePair() {
        String emoji = "😀";
        String text = "a".repeat(1499) + emoji + "tail";

        String cut = RagContextPacker.pack(List.of(hit(1, text))).getFirst().content();

        assertThat(cut).hasSize(1499);
        assertThat(Character.isHighSurrogate(cut.charAt(cut.length() - 1))).isFalse();
    }
}
