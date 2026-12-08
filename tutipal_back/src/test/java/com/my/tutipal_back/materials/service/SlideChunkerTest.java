package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AiClient;

/** slide-v1: page numbers off, title path split off, "(k/n)" slides merged, title-only and contents pages dropped. */
class SlideChunkerTest {

    private static AiClient.Page page(int n, String text) {
        return new AiClient.Page(n, text);
    }

    private static final String BODY_A = "인공신경망은 입력층, 은닉층, 출력층으로 구성된다";
    private static final String BODY_B = "U: 활성화 함수를 적용하기 전의 중간 계산 결과";

    @Test
    void pageNumberGoesAndTitlesBecomeTheHeaderLine() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(page(5, "5\n1. 신경망\n1.2 퍼셉트론\n" + BODY_A + "\n")));

        assertThat(spans).singleElement().satisfies(s -> {
            assertThat(s.pages()).containsExactly(5);
            assertThat(s.headingPath()).containsExactly("1. 신경망", "1.2 퍼셉트론");
            assertThat(s.content()).isEqualTo("1. 신경망 > 1.2 퍼셉트론\n" + BODY_A);
        });
    }

    @Test
    void continuedSlidesMergeIntoOneChunkWithoutTheCounter() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(7, "7\n1. 신경망\n1.4 구조 (1/2)\n" + BODY_A),
                page(8, "8\n1. 신경망\n1.4 구조 (2/2)\n" + BODY_B),
                page(9, "9\n2. 활성화 함수\n2.1 개요\n비선형성: 신경망이 비선형 문제를 풀게 한다")));

        assertThat(spans).hasSize(2);
        assertThat(spans.getFirst().pages()).containsExactly(7, 8);
        assertThat(spans.getFirst().content()).isEqualTo("1. 신경망 > 1.4 구조\n" + BODY_A + "\n" + BODY_B);
        assertThat(spans.get(1).firstPage()).isEqualTo(9);
    }

    @Test
    void titlesRepeatedByOcrWithOtherSpacingAreNotBodyOrExtraTitles() {
        // PDFBox reads the titles, the appended OCR text reads them again (other spacing) and then the body.
        String text = "7\n1. 신경망\n1.4 인공신경망의구조 (1/2)\n\n1. 신경망\n1.4 인공 신경망의 구조 (1/2)\n" + BODY_A;
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(page(7, text),
                page(8, "8\n1. 신경망\n1.4 인공신경망의구조 (2/2)\n" + BODY_B)));

        assertThat(spans).singleElement().satisfies(s -> {
            assertThat(s.headingPath()).containsExactly("1. 신경망", "1.4 인공신경망의구조");
            assertThat(s.content()).isEqualTo("1. 신경망 > 1.4 인공신경망의구조\n" + BODY_A + "\n" + BODY_B);
        });
    }

    @Test
    void unnumberedTitlesWithACounterAreTitlesToo() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(6, "6\n수업 마일스톤 (1/2)\n1주차: 파이썬 기초와 개발 환경 준비"),
                page(7, "7\n수업 마일스톤 (2/2)\n2주차: 머신러닝 기본 개념과 실습")));

        assertThat(spans).singleElement().satisfies(s -> {
            assertThat(s.headingPath()).containsExactly("수업 마일스톤");
            assertThat(s.pages()).containsExactly(6, 7);
        });
    }

    @Test
    void titleOnlySlidesAndContentsPagesMakeNoChunk() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(2, "2\n목차 Contents\n1. 신경망\n2. 활성화 함수\n3. 텐서플로우"),
                page(3, "목차\n1. 신경망 개요와 역사를 살펴봅니다"),
                page(4, "4\n1. 신경망\n1.1 개요 (1/2)\n"),          // image-only slide, no OCR text
                page(5, "5\n2. 활성화 함수\n"),
                page(6, "6\n1. 신경망\n1.1 개요 (2/2)\n" + BODY_A)));

        assertThat(spans).singleElement().satisfies(s -> {
            assertThat(s.pages()).containsExactly(6);
            assertThat(s.content()).isEqualTo("1. 신경망 > 1.1 개요\n" + BODY_A);
        });
    }

    @Test
    void mergingStopsAtTheLimitAndEveryChunkKeepsItsHeader() {
        String long1 = "가".repeat(800);
        String long2 = "나".repeat(800);
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(10, "10\n3. 예제 (1/2)\n" + long1),
                page(11, "11\n3. 예제 (2/2)\n" + long2)));

        assertThat(spans).hasSize(2).allSatisfy(s -> assertThat(s.content()).startsWith("3. 예제\n")
                .hasSizeLessThanOrEqualTo(SlideChunker.MAX_CHARS));
        assertThat(spans).extracting(SlideChunker.Span::firstPage).containsExactly(10, 11);

        assertThat(SlideChunker.spans(List.of(page(10, "3. 예제 (1/2)\n" + long1), page(11, "3. 예제 (2/2)\n" + long2)),
                2000)).singleElement().satisfies(s -> assertThat(s.pages()).containsExactly(10, 11));
    }

    @Test
    void aLongSlideIsCutWithinTheLimitAndEveryPieceKeepsItsHeader() {
        // one long paragraph, and many short ones: the overlap Chunker.split carries must still fit the limit
        String paragraph = "가".repeat(2500);
        String lines = String.join("\n\n", Collections.nCopies(70, "신경망 학습은 손실을 줄이는 방향으로 가중치를 고친다."));
        for (String text : List.of(paragraph, lines)) {
            List<SlideChunker.Span> spans = SlideChunker.spans(List.of(page(12, "12\n4. 학습\n" + text)));

            assertThat(spans).hasSizeGreaterThan(1).allSatisfy(s -> {
                assertThat(s.content()).startsWith("4. 학습\n").hasSizeLessThanOrEqualTo(SlideChunker.MAX_CHARS);
                assertThat(s.pages()).containsExactly(12);
            });
        }
    }

    @Test
    void aDroppedSlideInsideAMergedRunIsNotOneOfItsPages() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(7, "1. 구조 (1/3)\n" + BODY_A),
                page(8, "1. 구조 (2/3)\n"),                       // image-only, nothing read
                page(9, "1. 구조 (3/3)\n" + BODY_B)));

        assertThat(spans).singleElement().satisfies(s -> assertThat(s.pages()).containsExactly(7, 9));
    }

    @Test
    void pagesWithoutTitlesStayApartAndDocumentsWithoutPageNumbersWork() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(1, "FastAPI는 비동기 요청을 이벤트 루프에서 처리한다"),
                page(2, "동기 함수는 스레드 풀에서 실행되어 루프를 막지 않는다")));
        assertThat(spans).extracting(SlideChunker.Span::firstPage).containsExactly(1, 2);
        assertThat(spans.getFirst().headingPath()).isEmpty();

        List<Chunker.Chunk> chunks = SlideChunker.split(List.of(new AiClient.Page(null, "# 노트\n\n본문이 여기 있고 충분히 길다")));
        assertThat(chunks).singleElement().satisfies(c -> assertThat(c.page()).isNull());
    }

    @Test
    void differentSectionsDoNotMerge() {
        List<SlideChunker.Span> spans = SlideChunker.spans(List.of(
                page(3, "1. 신경망\n1.1 개요\n" + BODY_A),
                page(4, "1. 신경망\n1.2 구조\n" + BODY_B)));

        assertThat(spans).hasSize(2);
    }
}
