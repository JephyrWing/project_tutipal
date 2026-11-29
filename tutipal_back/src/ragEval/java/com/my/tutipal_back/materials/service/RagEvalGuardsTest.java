package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PT-86 eval harness guards (Gradle task ragEvalTest; not part of test/build): the sealed hash check aborts on a
 * changed query file, and a sealed row is scored once - retried only after a failure that persisted no result.
 */
class RagEvalGuardsTest {

    private static final String ROW = "sealed_char800-v1_cosine";

    @TempDir
    Path dir;

    private void sealedFiles(String queries) throws IOException {
        Files.writeString(dir.resolve("queries-sealed.jsonl"), queries, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("sealed.sha256"),
                RagEvalMain.sha256(queries.getBytes(StandardCharsets.UTF_8)) + "  queries-sealed.jsonl\n");
    }

    @Test
    void unchangedSealedFilePasses() throws IOException {
        sealedFiles("{\"id\":\"s-01\"}\n");

        assertThat(RagEvalMain.requireSealedUnchanged(dir)).containsEntry("match", true);
    }

    @Test
    void changedSealedFileAborts() throws IOException {
        sealedFiles("{\"id\":\"s-01\"}\n");
        Files.writeString(dir.resolve("queries-sealed.jsonl"), "{\"id\":\"s-01\"}\n{\"id\":\"tamper\"}\n");

        assertThatThrownBy(() -> RagEvalMain.requireSealedUnchanged(dir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sealed run aborted");
    }

    @Test
    void sealedRowIsScoredOnlyOnce() throws IOException {
        SealedRunGuard.begin(dir, ROW);
        Files.writeString(SealedRunGuard.results(dir, ROW), "{}\n");

        assertThat(SealedRunGuard.marker(dir, ROW)).exists();
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, ROW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void markerWithoutFailureRecordIsNotRetried() throws IOException {
        SealedRunGuard.begin(dir, ROW);   // e.g. the process was killed: no .failed, no result

        assertThat(SealedRunGuard.retryAllowed(dir, ROW)).isFalse();
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, ROW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failureWithoutPersistedResultAllowsOneRetryAndKeepsHistory() throws IOException {
        SealedRunGuard.begin(dir, ROW);
        SealedRunGuard.recordFailure(dir, ROW, new IllegalStateException("rerank down"), 4);

        assertThat(Files.readString(SealedRunGuard.failed(dir, ROW)))
                .contains("java.lang.IllegalStateException").contains("\"queries_scored_in_memory\":4")
                .contains("\"results_persisted\":false");
        assertThat(SealedRunGuard.retryAllowed(dir, ROW)).isTrue();

        SealedRunGuard.begin(dir, ROW);

        assertThat(SealedRunGuard.failed(dir, ROW)).doesNotExist();
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).anyMatch(n -> n.startsWith(ROW + ".failed-"));
        }
    }

    /** Runs begin() for the same row on two threads released together; returns how many succeeded. */
    private int concurrentBegins(String row) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        SealedRunGuard.begin(dir, row);
                        succeeded.incrementAndGet();
                    } catch (IllegalStateException | IOException expected) {
                        // the other starter won
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        return succeeded.get();
    }

    @Test
    void twoConcurrentStartsOfTheSameRowLetExactlyOneScore() throws Exception {
        for (int i = 0; i < 50; i++) {
            assertThat(concurrentBegins(ROW + "-" + i)).as("round %d", i).isEqualTo(1);
        }
    }

    @Test
    void twoConcurrentRetriesAfterAFailureLetExactlyOneScore() throws Exception {
        for (int i = 0; i < 30; i++) {
            String row = ROW + "-retry-" + i;
            SealedRunGuard.begin(dir, row);
            SealedRunGuard.recordFailure(dir, row, new IllegalStateException("rerank down"), 0);

            assertThat(concurrentBegins(row)).as("round %d", i).isEqualTo(1);
        }
    }

    // ---- sealed-v2 (2026-11-29 re-freeze) ----

    private void sealedV2Files(String queries) throws IOException {
        Files.writeString(dir.resolve("queries-sealed-v2.jsonl"), queries, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("sealed-v2.sha256"),
                RagEvalMain.sha256(queries.getBytes(StandardCharsets.UTF_8)) + "  queries-sealed-v2.jsonl\n");
    }

    @Test
    void committedSealedSetsMatchTheirHashes() throws IOException {
        assertThat(RagEvalMain.requireSealedUnchanged(RagEvalMain.ROOT, RagEvalMain.SealedSet.V1))
                .containsEntry("match", true)
                .containsEntry("actual", "a5a65b9fea3ef8965553e722a9ebc003ff0c61d554f3076aee9a014d98fc984b");
        assertThat(RagEvalMain.requireSealedUnchanged(RagEvalMain.ROOT, RagEvalMain.SealedSet.V2))
                .containsEntry("match", true);
    }

    @Test
    void sealedV2DiffersFromV1OnlyInTheTwoRewrittenQueries() throws IOException {
        List<RagEvalMain.Query> v1 = RagEvalMain.queries("sealed");
        List<RagEvalMain.Query> v2 = RagEvalMain.queries("sealed-v2");
        List<String> v1Lines = Files.readAllLines(RagEvalMain.ROOT.resolve("queries-sealed.jsonl"));
        List<String> v2Lines = Files.readAllLines(RagEvalMain.ROOT.resolve("queries-sealed-v2.jsonl"));

        assertThat(v2).hasSameSizeAs(v1);
        assertThat(v2Lines).hasSameSizeAs(v1Lines);
        for (int i = 0; i < v1.size(); i++) {
            RagEvalMain.Query a = v1.get(i);
            RagEvalMain.Query b = v2.get(i);
            assertThat(b.id()).isEqualTo(a.id());
            assertThat(b.gold()).isEqualTo(a.gold());
            assertThat(b.note()).isEqualTo(a.note());
            if (a.id().equals("sealed-02") || a.id().equals("sealed-24")) {
                assertThat(b.text()).isNotEqualTo(a.text());
            } else {
                assertThat(v2Lines.get(i)).as(a.id()).isEqualTo(v1Lines.get(i));
            }
        }
        assertThat(v2.get(1).text()).isEqualTo("쿠쿠 해싱에서 충돌로 자리를 내준 항목은 어디로 옮겨?");
        assertThat(v2.get(23).text()).isEqualTo("두 의사가 동시에 당직을 그만두려고 각자 자기 행만 수정하면 결과가 어떻게 돼?");
    }

    @Test
    void changedSealedV2FileAborts() throws IOException {
        sealedFiles("{\"id\":\"s-01\"}\n");
        sealedV2Files("{\"id\":\"s-01\"}\n");
        Files.writeString(dir.resolve("queries-sealed-v2.jsonl"), "{\"id\":\"s-01\"}\n{\"id\":\"tamper\"}\n");

        assertThatThrownBy(() -> RagEvalMain.requireSealedUnchanged(dir, RagEvalMain.SealedSet.V2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("queries-sealed-v2.jsonl")
                .hasMessageContaining("sealed run aborted");
        assertThat(RagEvalMain.requireSealedUnchanged(dir, RagEvalMain.SealedSet.V1)).containsEntry("match", true);
    }

    @Test
    void sealedV2NeedsItsOwnFrozenDecisionSection() throws IOException {
        Path report = dir.resolve("PT-86_RAG_EVAL.md");
        Files.writeString(report, "## 3. 동결 결정 (dev만 보고 sealed 전에 기록)\n", StandardCharsets.UTF_8);

        RagEvalMain.requireFrozenDecisions(report, RagEvalMain.SealedSet.V1);
        assertThatThrownBy(() -> RagEvalMain.requireFrozenDecisions(report, RagEvalMain.SealedSet.V2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sealed-v2 동결 결정");

        Files.writeString(report, "## 8. sealed-v2 동결 결정 (측정 전 기록)\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        RagEvalMain.requireFrozenDecisions(report, RagEvalMain.SealedSet.V2);
    }

    @Test
    void sealedSetArgumentSelectsV2RowsWithoutTouchingV1Names() {
        String v1 = RagEvalMain.split(RagEvalMain.options(new String[] {"search", "--split", "sealed"}));
        String v2 = RagEvalMain.split(RagEvalMain.options(new String[] {"search", "--split", "sealed", "--set", "v2"}));

        assertThat(v1).isEqualTo("sealed");
        assertThat(v2).isEqualTo("sealed-v2");
        assertThat(RagEvalMain.rowId(v1, "char800-v1", "cosine", false, 10)).isEqualTo(ROW);
        assertThat(RagEvalMain.rowId(v2, "section-v1", "rerank-a-len256", true, 10))
                .isEqualTo("sealed-v2_section-v1_rerank-a-len256_n10");
        assertThatThrownBy(() -> RagEvalMain.split(
                RagEvalMain.options(new String[] {"search", "--split", "dev", "--set", "v2"})))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RagEvalMain.SealedSet.of("v3")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sealedV2MarkerIsIndependentOfV1AndV1RowsStayBlocked() throws IOException {
        String v2Row = RagEvalMain.rowId(RagEvalMain.SealedSet.V2.split(), "char800-v1", "cosine", false, 10);
        SealedRunGuard.begin(dir, ROW);   // v1 row already scored
        Files.writeString(SealedRunGuard.results(dir, ROW), "{}\n");

        SealedRunGuard.begin(dir, v2Row);   // v2 row starts despite the finished v1 row

        assertThat(SealedRunGuard.marker(dir, v2Row)).exists();
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, ROW)).isInstanceOf(IllegalStateException.class);
        Files.writeString(SealedRunGuard.results(dir, v2Row), "{}\n");
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, v2Row)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failureAfterResultsWerePersistedIsNotRetried() throws IOException {
        SealedRunGuard.begin(dir, ROW);
        Files.writeString(SealedRunGuard.results(dir, ROW), "{}\n");
        SealedRunGuard.recordFailure(dir, ROW, new IOException("summary append failed"), 30);

        assertThat(SealedRunGuard.retryAllowed(dir, ROW)).isFalse();
    }
}
