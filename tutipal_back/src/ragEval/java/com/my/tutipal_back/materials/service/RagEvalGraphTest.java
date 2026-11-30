package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.my.tutipal_back.ai.client.AiAccessHeaders;
import com.my.tutipal_back.ai.client.RerankClient;
import com.my.tutipal_back.rag.dto.RagHit;

/**
 * PT-86 graph retrieval and three-way hybrid (docs/PT-86_RAG_EVAL.md 18절) on a tiny fake corpus: entity
 * normalisation, model-output parsing, graph scores with hop decay, three-way RRF, rerank of the top N, and the
 * graph-cache preflight.
 */
class RagEvalGraphTest {

    @TempDir
    Path dir;

    private static RagEvalMain.EvalChunk chunk(String file, String content) {
        return new RagEvalMain.EvalChunk("session-a", 1L, file, null, content);
    }

    private static RagEvalGraph.Extraction ext(List<String> entities, List<List<String>> relations) {
        return new RagEvalGraph.Extraction("x", entities, relations, true, 1, 10, null);
    }

    private static RagHit hit(String file, double similarity) {
        return new RagHit(file, null, "content of " + file, similarity);
    }

    // ---- normalisation and parsing ----

    @Test
    void normalizeLowercasesDropsSpacesAndPunctuationAndSplitsAParenthesisAlias() {
        assertThat(RagEvalGraph.normalize("교착 상태(Deadlock)")).containsExactly("교착상태", "deadlock");
        assertThat(RagEvalGraph.normalize("TCP/IP")).containsExactly("tcpip");
        assertThat(RagEvalGraph.normalize("B+ 트리")).containsExactly("b트리");
        assertThat(RagEvalGraph.normalize("C")).isEmpty();          // shorter than 2 characters
        assertThat(RagEvalGraph.normalize("  ")).isEmpty();
        assertThat(RagEvalGraph.normText("해시 테이블에서 충돌은?")).isEqualTo("해시테이블에서충돌은");
    }

    @Test
    void parseAcceptsStringOrObjectEntitiesAndArrayOrObjectRelations() {
        RagEvalGraph.Parsed p = RagEvalGraph.parse("""
                {"entities": ["해시 테이블", {"name": "충돌"}, ""],
                 "relations": [["해시 테이블", "겪는다", "충돌"], {"source": "충돌", "relation": "해결", "target": "체이닝"},
                               ["불완전"]]}""");

        assertThat(p.entities()).containsExactly("해시 테이블", "충돌");
        assertThat(p.relations()).containsExactly(List.of("해시 테이블", "겪는다", "충돌"), List.of("충돌", "해결", "체이닝"));
    }

    @Test
    void arrayRelationWithTheRelationLastIsReordered() {
        RagEvalGraph.Parsed p = RagEvalGraph.parse(
                "{\"entities\": [\"해시 테이블\", \"맵\"], \"relations\": [[\"해시 테이블\", \"맵\", \"불린다\"]]}");

        assertThat(p.relations()).containsExactly(List.of("해시 테이블", "불린다", "맵"));
    }

    @Test
    void parseRejectsNonJsonAndObjectsWithoutAnEntitiesArray() {
        assertThat(RagEvalGraph.parse("entities: 해시")).isNull();
        assertThat(RagEvalGraph.parse("{\"original\": {\"question\": \"q\"}, \"retry_feedback\": []}")).isNull();
        assertThat(RagEvalGraph.parse("{\"entities\": \"해시\"}")).isNull();
        assertThat(RagEvalGraph.parse("{\"entities\": []}").entities()).isEmpty();   // valid but empty
    }

    // ---- graph scores ----

    private RagEvalGraph.Graph sampleGraph() {
        Map<String, RagEvalGraph.Extraction> byContent = new HashMap<>();
        byContent.put("c1", ext(List.of("해시 테이블", "충돌"), List.of(List.of("충돌", "해결 방법", "체이닝"))));
        byContent.put("c2", ext(List.of("체이닝", "연결 리스트"), List.of()));
        byContent.put("c3", ext(List.of("교착 상태"), List.of()));
        byContent.put("c4", null);   // e.g. a chunk whose extraction failed
        return new RagEvalGraph.Graph(List.of(chunk("c1", "c1"), chunk("c2", "c2"), chunk("c3", "c3"), chunk("c4", "c4")),
                byContent::get);
    }

    @Test
    void graphHasNodesForEntitiesAndRelationEndpointsAndUndirectedEdges() {
        RagEvalGraph.Graph g = sampleGraph();

        assertThat(g.nodes()).isEqualTo(5);   // 해시테이블 충돌 체이닝 연결리스트 교착상태
        assertThat(g.edges()).isEqualTo(1);   // 충돌 - 체이닝
        assertThat(g.match("해시 테이블 충돌은 어떻게 풀어?")).containsExactly("충돌", "해시테이블");
        assertThat(g.hop(Set.of("충돌"))).containsExactly("체이닝");
    }

    @Test
    void scoreCountsMatchedEntitiesPlusHalfPerOneHopNeighbour() {
        RagEvalGraph.Graph g = sampleGraph();

        List<RagHit> top = g.top("충돌이 나면?", 20);

        // c1: 충돌 matched (1) + 체이닝 neighbour (0.5, c1 has it via the relation) = 1.5; c2: 체이닝 neighbour = 0.5
        assertThat(top).extracting(RagHit::filename).containsExactly("c1", "c2");
        assertThat(top).extracting(RagHit::similarity).containsExactly(1.5, 0.5);
        assertThat(g.top("페이지 교체", 20)).isEmpty();   // no dictionary entity in the query
        assertThat(g.top("충돌", 1)).hasSize(1);
    }

    // ---- three-way fusion and rerank ----

    @Test
    void threeWayRrfSumsAllListsAndKeepsTheCosineGate() {
        Map<String, Double> cos = Map.of(RagEvalBm25.key(hit("x", 0)), 0.8, RagEvalBm25.key(hit("y", 0)), 0.3,
                RagEvalBm25.key(hit("z", 0)), 0.2);

        List<RagHit> fused = RagEvalHybrid3.fuse(List.of(hit("x", 0.8)), List.of(hit("y", 5), hit("x", 4)),
                List.of(hit("y", 2), hit("z", 1)), cos);

        // y: 1/61 + 1/61; x: 1/61 + 1/62; z: 1/62
        assertThat(fused).extracting(RagHit::filename).containsExactly("y", "x", "z");
        assertThat(fused).extracting(RagHit::similarity).containsExactly(0.3, 0.8, 0.2);
        assertThat(RagEvalHybrid3.fuse(List.of(hit("x", 0.49)), List.of(hit("y", 5)), List.of(hit("y", 2)), cos))
                .isEmpty();
    }

    @Test
    void threeWayRrfEqualsTheTwoListFusionWhenTheGraphListIsEmpty() {
        List<RagHit> cosine = List.of(hit("a", 0.9), hit("b", 0.7));
        List<RagHit> bm25 = List.of(hit("c", 3), hit("a", 2));
        Map<String, Double> cos = Map.of(RagEvalBm25.key(hit("a", 0)), 0.9, RagEvalBm25.key(hit("b", 0)), 0.7,
                RagEvalBm25.key(hit("c", 0)), 0.4);

        assertThat(RagEvalHybrid3.fuse(cosine, bm25, List.of(), cos))
                .isEqualTo(RagEvalHybrid.fuse(cosine, bm25, cos));
    }

    private static RerankClient fakeReranker(double[] scores) {
        return new RerankClient("http://127.0.0.1:9", "", AiAccessHeaders.none(), Duration.ofSeconds(1)) {
            @Override
            public double[] rerank(String query, List<String> documents) {
                if (scores == null) {
                    throw new IllegalStateException("down");
                }
                return scores;
            }
        };
    }

    @Test
    void rerankReordersByScoreAndKeepsTheFusedOrderWhenSkippedOrFailed() {
        List<RagHit> c = List.of(hit("a", 0.9), hit("b", 0.8), hit("c", 0.7));

        assertThat(RagEvalHybrid3.rerank(fakeReranker(new double[] {0.1, 0.9, 0.5}), "q", c))
                .extracting(RagHit::filename).containsExactly("b", "c", "a");
        assertThat(RagEvalHybrid3.rerank(fakeReranker(null), "q", c)).isEqualTo(c);                    // failure
        assertThat(RagEvalHybrid3.rerank(fakeReranker(new double[] {1}), "q", c)).isEqualTo(c);         // wrong size
        assertThat(RagEvalHybrid3.rerank(fakeReranker(new double[] {Double.NaN, 1, 2}), "q", c)).isEqualTo(c);
        assertThat(RagEvalHybrid3.rerank(fakeReranker(new double[] {1}), "q", c.subList(0, 1)))
                .isEqualTo(c.subList(0, 1));                                                            // < 2
    }

    // ---- graph-cache preflight ----

    private Path graphCache(String content) throws IOException {
        Path f = dir.resolve("char800-v1.jsonl");
        Files.writeString(f, content, StandardCharsets.UTF_8);
        return f;
    }

    private static String line(String content) {
        return "{\"sha\":\"" + RagEvalMain.sha256(content) + "\",\"entities\":[\"해시\"],\"relations\":[],\"ok\":true,"
                + "\"attempts\":1,\"ms\":5,\"error\":null}\n";
    }

    @Test
    void graphPreflightNeedsEveryChunkAndOnSealedRowsThePinnedHash() throws IOException {
        List<RagEvalMain.EvalChunk> chunks = List.of(chunk("a", "첫 조각"), chunk("b", "둘째 조각"));
        Path pin = dir.resolve("graph-cache.sha256");

        Path partial = graphCache(line("첫 조각"));
        assertThatThrownBy(() -> RagEvalSearch.requireGraph(partial, pin, chunks, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("incomplete");

        Path full = graphCache(line("첫 조각") + line("둘째 조각"));
        assertThat(RagEvalSearch.requireGraph(full, pin, chunks, false)).hasSize(2);   // dev: no pin needed
        assertThatThrownBy(() -> RagEvalSearch.requireGraph(full, pin, chunks, true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("sealed run aborted");

        Files.writeString(pin, RagEvalMain.sha256(Files.readAllBytes(full)) + "  char800-v1.jsonl\n");
        assertThat(RagEvalSearch.requireGraph(full, pin, chunks, true)).hasSize(2);
        Files.writeString(full, line("첫 조각") + line("둘째 조각") + line("셋째"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> RagEvalSearch.requireGraph(full, pin, chunks, true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not match");
        assertThatThrownBy(() -> RagEvalSearch.requireGraph(dir.resolve("none.jsonl"), pin, chunks, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("missing");
    }
}
