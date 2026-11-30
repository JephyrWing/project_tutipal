package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        // was "v3" before sealed-v3 existed; still: an unknown set id is rejected
        assertThatThrownBy(() -> RagEvalMain.SealedSet.of("v4")).isInstanceOf(IllegalArgumentException.class);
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

    // ---- sealed-v3 (2026-11-29: v2's 30 lines + 60 new queries, frozen before any v3 row) ----

    private static final String V3_SHA256 = "5784db49bab53f92c781bc7631fe77408c6339bc49a046f11699698ba96f9d73";

    @Test
    void committedSealedV3MatchesItsHash() throws IOException {
        assertThat(RagEvalMain.requireSealedUnchanged(RagEvalMain.ROOT, RagEvalMain.SealedSet.V3))
                .containsEntry("match", true)
                .containsEntry("actual", V3_SHA256);
    }

    @Test
    void sealedV3StartsWithSealedV2ByteForByteThenSixtyNewQueries() throws IOException {
        byte[] v2 = Files.readAllBytes(RagEvalMain.ROOT.resolve("queries-sealed-v2.jsonl"));
        byte[] v3 = Files.readAllBytes(RagEvalMain.ROOT.resolve("queries-sealed-v3.jsonl"));
        assertThat(Arrays.copyOf(v3, v2.length)).isEqualTo(v2);

        List<RagEvalMain.Query> fresh = RagEvalMain.queries("sealed-v3").subList(30, 90);
        assertThat(RagEvalMain.queries("sealed-v3")).hasSize(90);
        for (int i = 0; i < fresh.size(); i++) {
            assertThat(fresh.get(i).id()).isEqualTo(String.format("sealed-%02d", 31 + i));
        }
        for (String session : List.of("session-a", "session-b")) {
            List<RagEvalMain.Query> mine = fresh.stream().filter(q -> q.session().equals(session)).toList();
            assertThat(mine).as(session).hasSize(30);
            assertThat(mine.stream().filter(RagEvalMain.Query::answerable)).as(session).hasSize(24);
            assertThat(mine.stream().filter(q -> q.note().startsWith("type=multi"))).as(session).hasSize(3);
        }
    }

    @Test
    void changedSealedV3FileAbortsWithoutTouchingV1OrV2() throws IOException {
        sealedFiles("{\"id\":\"s-01\"}\n");
        sealedV2Files("{\"id\":\"s-01\"}\n");
        String v3 = "{\"id\":\"s-01\"}\n{\"id\":\"s-31\"}\n";
        Files.writeString(dir.resolve("queries-sealed-v3.jsonl"), v3, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("sealed-v3.sha256"),
                RagEvalMain.sha256(v3.getBytes(StandardCharsets.UTF_8)) + "  queries-sealed-v3.jsonl\n");

        assertThat(RagEvalMain.requireSealedUnchanged(dir, RagEvalMain.SealedSet.V3)).containsEntry("match", true);
        Files.writeString(dir.resolve("queries-sealed-v3.jsonl"), v3 + "{\"id\":\"tamper\"}\n");

        assertThatThrownBy(() -> RagEvalMain.requireSealedUnchanged(dir, RagEvalMain.SealedSet.V3))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("queries-sealed-v3.jsonl")
                .hasMessageContaining("sealed run aborted");
        assertThat(RagEvalMain.requireSealedUnchanged(dir, RagEvalMain.SealedSet.V1)).containsEntry("match", true);
        assertThat(RagEvalMain.requireSealedUnchanged(dir, RagEvalMain.SealedSet.V2)).containsEntry("match", true);
    }

    @Test
    void sealedV3NeedsItsOwnFrozenDecisionSectionAndTheReportHasIt() throws IOException {
        Path report = dir.resolve("PT-86_RAG_EVAL.md");
        Files.writeString(report, "## 3. 동결 결정\n## 8. sealed-v2 동결 결정 (측정 전 기록)\n", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> RagEvalMain.requireFrozenDecisions(report, RagEvalMain.SealedSet.V3))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sealed-v3 동결 결정");
        RagEvalMain.requireFrozenDecisions(Path.of("../docs/PT-86_RAG_EVAL.md"), RagEvalMain.SealedSet.V3);
    }

    @Test
    void sealedSetArgumentSelectsV3RowsAndKeepsV1V2Names() {
        String v3 = RagEvalMain.split(RagEvalMain.options(new String[] {"search", "--split", "sealed", "--set", "v3"}));

        assertThat(v3).isEqualTo("sealed-v3");
        assertThat(RagEvalMain.SealedSet.ofSplit("sealed-v3")).isSameAs(RagEvalMain.SealedSet.V3);
        assertThat(RagEvalMain.SealedSet.ofSplit("sealed-v2")).isSameAs(RagEvalMain.SealedSet.V2);
        assertThat(RagEvalMain.SealedSet.ofSplit("sealed")).isSameAs(RagEvalMain.SealedSet.V1);
        assertThat(RagEvalMain.SealedSet.ofSplit("dev")).isNull();
        assertThat(RagEvalMain.rowId(v3, "section-v1", "rerank-a-len256", true, 10))
                .isEqualTo("sealed-v3_section-v1_rerank-a-len256_n10");
        assertThat(RagEvalMain.rowId(v3, "char800-v1", "cosine", false, 10)).isEqualTo("sealed-v3_char800-v1_cosine");
    }

    private static Map<String, Object> row(String id, boolean hit, double rr3, String... topFiles) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("hit3", hit);
        row.put("rr3", rr3);
        List<Map<String, Object>> top = new ArrayList<>();
        for (String f : topFiles) {
            Map<String, Object> t = new HashMap<>();
            t.put("file", f.contains("#") ? f.substring(0, f.indexOf('#')) : f);
            t.put("page", f.contains("#") ? Integer.valueOf(f.substring(f.indexOf('#') + 1)) : null);
            top.add(t);
        }
        row.put("top3", top);
        return row;
    }

    @Test
    void newSixtySubsetUsesOnlyTheGivenIdsAndTheRowMetricDefinitions() {
        var gold = List.of(new RagEvalMain.Gold("session-b/b4.pdf", 4, "x"));
        List<RagEvalMain.Query> queries = List.of(
                new RagEvalMain.Query("sealed-01", "session-b", "old", gold, "type=fact"),
                new RagEvalMain.Query("sealed-31", "session-b", "new hit", gold, "type=fact"),
                new RagEvalMain.Query("sealed-32", "session-b", "new miss", gold, "type=fact"),
                new RagEvalMain.Query("sealed-33", "session-b", "new none", List.of(), "type=noanswer"));
        List<Map<String, Object>> rows = List.of(
                row("sealed-01", true, 1.0, "b4.pdf#4"),
                row("sealed-31", true, 0.5, "b5.txt", "b4.pdf#4", "b4.pdf#5"),
                row("sealed-32", false, 0.0, "b4.pdf#4"),
                row("sealed-33", false, 0.0, "b1.md"));

        var subset = RagEvalSearch.subset(rows, queries, Set.of("sealed-31", "sealed-32", "sealed-33"));

        assertThat(subset).containsEntry("queries", 3).containsEntry("answerable", 2).containsEntry("hit3", 1)
                .containsEntry("mrr3", 0.25).containsEntry("source_consistency", 0.5)
                .containsEntry("no_answer", 1).containsEntry("no_answer_accuracy", 0.0);
    }

    @Test
    void newInV3IsExactlyTheSixtyQueriesNotCarriedOverFromV2() throws IOException {
        var ids = RagEvalSearch.newInV3(RagEvalMain.queries("sealed-v3"));

        assertThat(ids).hasSize(60).contains("sealed-31", "sealed-90").doesNotContain("sealed-30", "sealed-02");
    }

    @Test
    void sealedV3MarkerIsIndependentOfFinishedV1AndV2Rows() throws IOException {
        String v2Row = RagEvalMain.rowId(RagEvalMain.SealedSet.V2.split(), "char800-v1", "cosine", false, 10);
        String v3Row = RagEvalMain.rowId(RagEvalMain.SealedSet.V3.split(), "char800-v1", "cosine", false, 10);
        for (String done : List.of(ROW, v2Row)) {
            SealedRunGuard.begin(dir, done);
            Files.writeString(SealedRunGuard.results(dir, done), "{}\n");
        }

        SealedRunGuard.begin(dir, v3Row);

        assertThat(SealedRunGuard.marker(dir, v3Row)).exists();
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, ROW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, v2Row)).isInstanceOf(IllegalStateException.class);
        Files.writeString(SealedRunGuard.results(dir, v3Row), "{}\n");
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, v3Row)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failureAfterResultsWerePersistedIsNotRetried() throws IOException {
        SealedRunGuard.begin(dir, ROW);
        Files.writeString(SealedRunGuard.results(dir, ROW), "{}\n");
        SealedRunGuard.recordFailure(dir, ROW, new IOException("summary append failed"), 30);

        assertThat(SealedRunGuard.retryAllowed(dir, ROW)).isFalse();
    }

    // ---- sealed-v3 hybrid-rrf (pre-registered in 14절, measured after the v3 cosine/rerank rows) ----

    @Test
    void hybridRowNameIsItsOwnAndScoredOnceIndependentlyOfTheV3CosineRow() throws IOException {
        String split = RagEvalMain.split(RagEvalMain.options(new String[] {"search", "--split", "sealed", "--set", "v3"}));
        String cosineRow = RagEvalMain.rowId(split, "char800-v1", "cosine", false, 20);
        String hybridRow = RagEvalMain.rowId(split, "char800-v1", RagEvalHybrid.MODE, false, 20);
        assertThat(hybridRow).isEqualTo("sealed-v3_char800-v1_hybrid-rrf");
        assertThat(RagEvalMain.rowId(split, "section-v1", RagEvalHybrid.MODE, false, 20))
                .isEqualTo("sealed-v3_section-v1_hybrid-rrf");
        SealedRunGuard.begin(dir, cosineRow);   // the v3 cosine row is finished
        Files.writeString(SealedRunGuard.results(dir, cosineRow), "{}\n");

        SealedRunGuard.begin(dir, hybridRow);

        assertThat(SealedRunGuard.marker(dir, hybridRow)).exists();
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, cosineRow)).isInstanceOf(IllegalStateException.class);
        Files.writeString(SealedRunGuard.results(dir, hybridRow), "{}\n");
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, hybridRow)).isInstanceOf(IllegalStateException.class);
        assertThat(SealedRunGuard.retryAllowed(dir, hybridRow)).isFalse();
    }

    @Test
    void sealedHybridRejectsACustomLabelSoTheChunkerCannotGetASecondMarker() {
        Map<String, String> custom = RagEvalMain.options(new String[] {"search", "--split", "sealed", "--set", "v3",
                "--mode", RagEvalHybrid.MODE, "--label", "hybrid-rrf-again"});
        Map<String, String> plain = RagEvalMain.options(new String[] {"search", "--split", "sealed", "--set", "v3",
                "--mode", RagEvalHybrid.MODE});

        assertThatThrownBy(() -> RagEvalSearch.label(custom, RagEvalHybrid.MODE, RagEvalMain.SealedSet.V3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--label");
        assertThat(RagEvalSearch.label(plain, RagEvalHybrid.MODE, RagEvalMain.SealedSet.V3)).isEqualTo("hybrid-rrf");
        // dev hybrid and the other modes keep accepting --label as before
        assertThat(RagEvalSearch.label(custom, RagEvalHybrid.MODE, null)).isEqualTo("hybrid-rrf-again");
        assertThat(RagEvalSearch.label(Map.of("label", "rerank-a-len256"), "rerank", RagEvalMain.SealedSet.V3))
                .isEqualTo("rerank-a-len256");
    }

    // ---- sealed-v3 graph / three-way hybrid rows (pre-registered in 18절) ----

    @Test
    void committedGraphPinsAreThePreRegisteredHashes() throws IOException {
        // 18절 2항: the hashes written in the pre-registration, independent of whatever cache is on disk
        List<String> pins = Files.readAllLines(RagEvalMain.ROOT.resolve(RagEvalSearch.GRAPH_PIN_FILE)).stream()
                .filter(l -> !l.isBlank()).map(String::trim).toList();

        assertThat(pins).containsExactly(
                "26c5bda75241c429bf7e8f101721588a392f954fa7713860cbdc6cc2a87bb73f  char800-v1.jsonl",
                "011b8f54d23bf3fcf847db0bfdcd05448c2455a3d6ab088e235a7dda736c6142  section-v1.jsonl");
        String report = Files.readString(Path.of("../docs/PT-86_RAG_EVAL.md"));
        assertThat(report).contains("26c5bda75241c429bf7e8f101721588a392f954fa7713860cbdc6cc2a87bb73f",
                "011b8f54d23bf3fcf847db0bfdcd05448c2455a3d6ab088e235a7dda736c6142");
    }

    @Test
    void threeWayRowsHaveTheirOwnNamesMarkersLabelsAndPreRegistration() throws IOException {
        String split = RagEvalMain.SealedSet.V3.split();
        String h3 = RagEvalMain.rowId(split, "char800-v1", RagEvalSearch.label(Map.of(), RagEvalHybrid3.MODE,
                RagEvalMain.SealedSet.V3), false, 20);
        String h3r = RagEvalMain.rowId(split, "section-v1", RagEvalSearch.label(Map.of(), RagEvalHybrid3.MODE_RERANK,
                RagEvalMain.SealedSet.V3), false, 20);
        assertThat(h3).isEqualTo("sealed-v3_char800-v1_hybrid3-rrf");
        assertThat(h3r).isEqualTo("sealed-v3_section-v1_hybrid3-rrf-rerank-a");
        assertThatThrownBy(() -> RagEvalSearch.label(Map.of("label", "x"), RagEvalHybrid3.MODE_RERANK,
                RagEvalMain.SealedSet.V3)).isInstanceOf(IllegalArgumentException.class);
        // any --label is refused on a sealed harness-only row, even one equal to the mode (18절 "--label을 따로 주거나")
        assertThatThrownBy(() -> RagEvalSearch.label(Map.of("label", RagEvalHybrid3.MODE), RagEvalHybrid3.MODE,
                RagEvalMain.SealedSet.V3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RagEvalSearch.label(Map.of("label", RagEvalHybrid.MODE), RagEvalHybrid.MODE,
                RagEvalMain.SealedSet.V3)).isInstanceOf(IllegalArgumentException.class);

        String hybridRow = "sealed-v3_char800-v1_hybrid-rrf";   // finished two-list row
        SealedRunGuard.begin(dir, hybridRow);
        Files.writeString(SealedRunGuard.results(dir, hybridRow), "{}\n");
        SealedRunGuard.begin(dir, h3);
        SealedRunGuard.begin(dir, h3r);
        Files.writeString(SealedRunGuard.results(dir, h3), "{}\n");
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, h3)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SealedRunGuard.begin(dir, hybridRow)).isInstanceOf(IllegalStateException.class);

        Path report = dir.resolve("report.md");
        Files.writeString(report, "## 14. sealed-v3 하이브리드 사전 등록\n");   // only the two-list registration
        assertThatThrownBy(() -> RagEvalSearch.requireHybridAllowed(RagEvalHybrid3.MODE, RagEvalMain.SealedSet.V3,
                report)).isInstanceOf(IllegalStateException.class).hasMessageContaining("3중 하이브리드 사전 등록");
        assertThatThrownBy(() -> RagEvalSearch.requireHybridAllowed(RagEvalHybrid3.MODE_RERANK,
                RagEvalMain.SealedSet.V2, report)).isInstanceOf(IllegalArgumentException.class);
        RagEvalSearch.requireHybridAllowed(RagEvalHybrid3.MODE, RagEvalMain.SealedSet.V3,
                Path.of("../docs/PT-86_RAG_EVAL.md"));
        RagEvalSearch.requireHybridAllowed(RagEvalHybrid3.MODE_RERANK, RagEvalMain.SealedSet.V3,
                Path.of("../docs/PT-86_RAG_EVAL.md"));
    }

    @Test
    void hybridRowFailureWithoutResultAllowsOneRetryLikeAnyOtherSealedRow() throws IOException {
        String hybridRow = "sealed-v3_section-v1_hybrid-rrf";
        SealedRunGuard.begin(dir, hybridRow);
        SealedRunGuard.recordFailure(dir, hybridRow, new IllegalStateException("boom"), 4);

        assertThat(SealedRunGuard.retryAllowed(dir, hybridRow)).isTrue();
        SealedRunGuard.begin(dir, hybridRow);
        assertThat(SealedRunGuard.retryAllowed(dir, hybridRow)).isFalse();
    }

    @Test
    void sealedHybridNeedsThePreRegistrationSectionAndOnlyRunsOnV3() throws IOException {
        Path report = dir.resolve("report.md");
        Files.writeString(report, "## 11. sealed-v3 동결 결정\n");

        assertThatThrownBy(() -> RagEvalSearch.requireHybridAllowed(RagEvalHybrid.MODE, RagEvalMain.SealedSet.V3, report))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sealed-v3 하이브리드 사전 등록");
        assertThatThrownBy(() -> RagEvalSearch.requireHybridAllowed(RagEvalHybrid.MODE, RagEvalMain.SealedSet.V2,
                Path.of("../docs/PT-86_RAG_EVAL.md"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RagEvalSearch.requireHybridAllowed(RagEvalHybrid.MODE, RagEvalMain.SealedSet.V1,
                Path.of("../docs/PT-86_RAG_EVAL.md"))).isInstanceOf(IllegalArgumentException.class);
        // other modes and dev (no sealed set) are not affected
        RagEvalSearch.requireHybridAllowed("cosine", RagEvalMain.SealedSet.V3, report);
        RagEvalSearch.requireHybridAllowed(RagEvalHybrid.MODE, null, report);
        // the committed report has the pre-registration
        RagEvalSearch.requireHybridAllowed(RagEvalHybrid.MODE, RagEvalMain.SealedSet.V3,
                Path.of("../docs/PT-86_RAG_EVAL.md"));
    }
}
