package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.my.tutipal_back.ai.client.AiClient;

/** profile command (docs/RAG_PDF_PREPROCESS_FINDINGS.md): input selection, guards and page statistics. */
class RagEvalProfileTest {

    @Test
    void ownPageDumpsAreNeverMaterial() {
        assertThat(RagEvalProfile.isMaterial("01.강의.PDF")).isTrue();
        assertThat(RagEvalProfile.isMaterial("notes.md")).isTrue();
        assertThat(RagEvalProfile.isMaterial("a.txt")).isTrue();
        assertThat(RagEvalProfile.isMaterial("01.강의.pdf.extracted.txt")).isFalse();
        assertThat(RagEvalProfile.isMaterial("image.png")).isFalse();
    }

    @Test
    void outputFolderMustDifferFromInputFolder(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.txt"), "본문입니다");
        assertThatThrownBy(() -> RagEvalProfile.run(Map.of("dir", dir.toString(), "out", dir.resolve(".").toString())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.list(dir).count()).isEqualTo(1);   // nothing written
    }

    @Test
    void runWritesSummaryAndDumpsAndIgnoresEarlierDumps(@TempDir Path dir, @TempDir Path out) throws Exception {
        Files.writeString(dir.resolve("a.txt"), "첫 문단입니다.\n\n둘째 문단입니다.");
        Files.writeString(dir.resolve("old.pdf.extracted.txt"), "예전 덤프");
        RagEvalProfile.run(Map.of("dir", dir.toString(), "out", out.toString()));
        assertThat(out.resolve("a.txt.extracted.txt")).exists();
        String json = Files.readString(out.resolve("profile.json"));
        assertThat(json).contains("\"a.txt\"").doesNotContain("old.pdf.extracted.txt");
    }

    @Test
    void failedRerunRemovesThePreviousSummary(@TempDir Path dir, @TempDir Path out) throws Exception {
        Files.writeString(dir.resolve("a.txt"), "첫 문단입니다.");
        RagEvalProfile.run(Map.of("dir", dir.toString(), "out", out.toString()));
        assertThat(out.resolve("profile.json")).exists();
        Files.write(dir.resolve("broken.pdf"), new byte[] {1, 2, 3});
        assertThatThrownBy(() -> RagEvalProfile.run(Map.of("dir", dir.toString(), "out", out.toString())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(out.resolve("profile.json")).doesNotExist();
    }

    @Test
    void rerunRemovesDumpsOfFilesNoLongerInTheInput(@TempDir Path dir, @TempDir Path out) throws Exception {
        Files.writeString(dir.resolve("a.txt"), "첫 문단입니다.");
        Files.writeString(dir.resolve("b.txt"), "둘째 자료입니다.");
        RagEvalProfile.run(Map.of("dir", dir.toString(), "out", out.toString()));
        Files.delete(dir.resolve("b.txt"));
        RagEvalProfile.run(Map.of("dir", dir.toString(), "out", out.toString()));
        assertThat(out.resolve("a.txt.extracted.txt")).exists();
        assertThat(out.resolve("b.txt.extracted.txt")).doesNotExist();
    }

    @Test
    void optionNeedsDirFromArgsOrEnvironment() {
        assertThat(RagEvalProfile.option(Map.of("dir", "C:/x"), "dir", "RAG_PROFILE_TEST_UNSET", null)).isEqualTo("C:/x");
        assertThat(RagEvalProfile.option(Map.of(), "out", "RAG_PROFILE_TEST_UNSET", "build/p")).isEqualTo("build/p");
        assertThatThrownBy(() -> RagEvalProfile.option(Map.of(), "dir", "RAG_PROFILE_TEST_UNSET", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void profileCountsNearEmptyPagesPageNumbersAndRepeatedTitles() {
        String body = "본문 설명이 충분히 길게 이어지는 슬라이드 내용입니다. 신경망은 입력층과 은닉층과 출력층으로 이루어진다.";
        List<AiClient.Page> pages = List.of(
                new AiClient.Page(1, "1\n1. 신경망\n" + body),
                new AiClient.Page(2, "2\n1. 신경망\n1.4 구조 (1/2)"),          // title only: near-empty
                new AiClient.Page(3, "3\n1. 신경망\n" + body + " 다층"),
                new AiClient.Page(4, "4\n2. 활성화 함수\n" + body + " 시그모이드"));
        Map<String, Object> row = RagEvalProfile.profile("x.pdf", pages);
        assertThat(row.get("near_empty_pages")).isEqualTo(1);
        assertThat(row.get("near_empty_page_numbers")).isEqualTo(List.of(2));
        assertThat(row.get("page_number_only_lines")).isEqualTo(4L);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> repeated = (List<Map<String, Object>>) row.get("repeated_lines");
        assertThat(repeated).extracting(m -> m.get("line")).containsExactly("1. 신경망");
    }
}
