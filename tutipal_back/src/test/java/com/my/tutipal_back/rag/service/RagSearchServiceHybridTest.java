package com.my.tutipal_back.rag.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.RerankClient;
import com.my.tutipal_back.ai.client.RerankUnavailableException;
import com.my.tutipal_back.ai.client.TokenizeClient;
import com.my.tutipal_back.ai.client.TokenizeUnavailableException;
import com.my.tutipal_back.rag.config.RagContextProperties;
import com.my.tutipal_back.rag.config.RagHybridProperties;
import com.my.tutipal_back.rag.config.RagRerankProperties;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.repository.RagSearchRepository;
import com.my.tutipal_back.rag.repository.RagSearchRepository.ChunkTokens;
import com.my.tutipal_back.rag.repository.RagSearchRepository.TokenFingerprint;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Adopted retrieval (docs/PT-86_RAG_EVAL.md 34-35): C = cosine top 20 (&gt;= 0.5) -> empty C returns empty ->
 * B = Kiwi BM25 top 20 -> U = C then B-only -> rerank -> top 5. Ops fallbacks: tokenize/BM25 failure -> U = C;
 * rerank failure / size mismatch -> cosine order of C. Logs carry stage + reason codes only.
 */
class RagSearchServiceHybridTest {

    private static final long SESSION = 7L;
    private static final String MODEL = "bge-m3";
    private static final String TOKENIZER = "kiwi-0.25.1-m0.25.0-r1";
    private static final String QUERY = "SECRET-QUERY 큐와 스택의 차이";
    private static final int K = 5;

    private final AiClient ai = mock(AiClient.class);
    private final RagSearchRepository repository = mock(RagSearchRepository.class);
    private final RerankClient reranker = mock(RerankClient.class);
    private final TokenizeClient tokenizer = mock(TokenizeClient.class);
    private final TokenizerVersion version = new TokenizerVersion();
    private String vector;

    private ListAppender<ILoggingEvent> logs;
    private Logger searchLogger;

    @BeforeEach
    void setUp() {
        float[] v = new float[1024];
        v[0] = 1;
        vector = AiClient.pgVector(v);
        when(repository.hasChunks(SESSION)).thenReturn(true);
        when(ai.embedWithModel(List.of(QUERY))).thenReturn(new AiClient.EmbedResponse(MODEL, List.of(v)));
        when(reranker.isConfigured()).thenReturn(true);
        when(tokenizer.isConfigured()).thenReturn(true);
        searchLogger = (Logger) LoggerFactory.getLogger("com.my.tutipal_back.materials.service.MaterialService");
        logs = new ListAppender<>();
        logs.start();
        searchLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        searchLogger.detachAppender(logs);
    }

    private RagSearchService service(boolean rerankOn, boolean hybridOn) {
        return new RagSearchService(ai, repository, reranker,
                new RagRerankProperties(rerankOn, 20, Duration.ofSeconds(3), 2), tokenizer,
                new RagHybridProperties(hybridOn, 20, Duration.ofSeconds(1), Duration.ofSeconds(30), null),
                RagContextProperties.defaults(), version);
    }

    private static RagHit cos(int i, double similarity) {
        return new RagHit("c" + i + ".pdf", i, "cosine content " + i, similarity);
    }

    private static RagHit bm(int i) {
        return new RagHit("b" + i + ".pdf", i, "bm25 content " + i, 0.31);
    }

    private static List<RagHit> cosines(int n) {
        return IntStream.range(0, n).mapToObj(i -> cos(i, 0.9 - i * 0.01)).toList();
    }

    private void cosineReturns(List<RagHit> hits) {
        when(repository.findNearest(eq(SESSION), eq(MODEL), eq(vector), anyInt())).thenReturn(hits);
    }

    private void queryTokens(List<String> tokens) {
        when(tokenizer.tokenize(eq(List.of(QUERY)), any())).thenReturn(
                new TokenizeClient.Result(TOKENIZER, List.of(tokens)));
    }

    /** BM25 docs: one per id with the single token "큐" repeated; findByIds maps ids to hits in the given order. */
    private void bm25Returns(List<Long> ids, List<RagHit> hits) {
        List<ChunkTokens> docs = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            docs.add(new ChunkTokens(ids.get(i), List.of("큐", "x" + i)));
        }
        docs.add(new ChunkTokens(9999L, List.of("관계없음")));
        when(repository.tokenFingerprint(SESSION, MODEL, TOKENIZER)).thenReturn(fingerprint(docs));
        when(repository.findTokens(SESSION, MODEL, TOKENIZER)).thenReturn(docs);
        when(repository.findByIds(SESSION, MODEL, vector, ids)).thenReturn(hits);
    }

    private static TokenFingerprint fingerprint(List<ChunkTokens> docs) {
        return new TokenFingerprint(docs.size(),
                Bm25IndexCacheTest.digest(TOKENIZER, docs.stream().mapToLong(ChunkTokens::id).toArray()));
    }

    @SuppressWarnings("unchecked")
    private List<String> rerankedDocuments() {
        ArgumentCaptor<List<String>> docs = ArgumentCaptor.forClass(List.class);
        verify(reranker).rerank(eq(QUERY), docs.capture());
        return docs.getValue();
    }

    private List<String> messages() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void unionIsCosineOrderThenBm25OnlyAndRerankPicksTheTop() {
        cosineReturns(List.of(cos(1, 0.9), cos(2, 0.8)));
        queryTokens(List.of("큐", "스택"));
        // BM25 found c2 again (same file|page|content) and one chunk cosine missed
        bm25Returns(List.of(101L, 102L), List.of(cos(2, 0.8), bm(1)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.9});

        List<RagHit> result = service(true, true).search(SESSION, QUERY, K);

        assertThat(rerankedDocuments()).containsExactly("cosine content 1", "cosine content 2", "bm25 content 1");
        assertThat(result).containsExactly(bm(1), cos(2, 0.8), cos(1, 0.9));
        // similarity stays the cosine value, also for the BM25-only chunk
        assertThat(result.getFirst().similarity()).isEqualTo(0.31);
    }

    @Test
    void emptyCosineCandidatesReturnEmptyWithoutTokenizeOrRerank() {
        cosineReturns(List.of(cos(1, 0.49), cos(2, 0.2)));

        assertThat(service(true, true).search(SESSION, QUERY, K)).isEmpty();
        verifyNoInteractions(tokenizer, reranker);
        verify(repository, never()).findTokens(anyLong(), anyString(), anyString());
    }

    private static long anyLong() {
        return org.mockito.ArgumentMatchers.anyLong();
    }

    @Test
    void tokenizeFailureFallsBackToCosineCandidatesOnly() {
        cosineReturns(cosines(3));
        when(tokenizer.tokenize(anyList(), any())).thenThrow(new TokenizeUnavailableException("timeout"));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.3, 0.2});

        List<RagHit> result = service(true, true).search(SESSION, QUERY, K);

        assertThat(rerankedDocuments()).hasSize(3);
        assertThat(result).extracting(RagHit::filename).containsExactly("c1.pdf", "c2.pdf", "c0.pdf");
        verify(repository, never()).findTokens(anyLong(), anyString(), anyString());
        assertThat(messages()).anyMatch(m -> m.contains("material hybrid fallback: tokenize-timeout"));
    }

    @Test
    void unexpectedTokenizeErrorAlsoFallsBackWithItsClassName() {
        cosineReturns(cosines(3));
        when(tokenizer.tokenize(anyList(), any())).thenThrow(new IllegalStateException("contains " + QUERY));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.3, 0.2, 0.1});

        assertThat(service(true, true).search(SESSION, QUERY, K)).hasSize(3);
        assertThat(messages()).anyMatch(m -> m.contains("tokenize-IllegalStateException"));
    }

    @Test
    void bm25StorageFailureFallsBackToCosineCandidatesOnly() {
        cosineReturns(cosines(3));
        queryTokens(List.of("큐"));
        when(repository.tokenFingerprint(SESSION, MODEL, TOKENIZER)).thenReturn(new TokenFingerprint(3, "d3"));
        when(repository.findTokens(SESSION, MODEL, TOKENIZER)).thenThrow(new IllegalStateException("db down"));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.3, 0.2, 0.1});

        List<RagHit> result = service(true, true).search(SESSION, QUERY, K);

        assertThat(result).extracting(RagHit::filename).containsExactly("c0.pdf", "c1.pdf", "c2.pdf");
        assertThat(messages()).anyMatch(m -> m.contains("material hybrid fallback: bm25-IllegalStateException"));
    }

    @Test
    void storedTokensAreReadForTheTokenizerVersionOfTheQueryResponse() {
        cosineReturns(cosines(2));
        when(tokenizer.tokenize(anyList(), any())).thenReturn(
                new TokenizeClient.Result("kiwi-new-r2", List.of(List.of("큐"))));
        when(repository.tokenFingerprint(SESSION, MODEL, "kiwi-new-r2")).thenReturn(new TokenFingerprint(0, ""));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.2, 0.1});

        assertThat(service(true, true).search(SESSION, QUERY, K)).hasSize(2);
        verify(repository).tokenFingerprint(SESSION, MODEL, "kiwi-new-r2");
        // no chunk has tokens of this version yet: nothing to load
        verify(repository, never()).findTokens(anyLong(), anyString(), anyString());
        verify(repository, never()).findByIds(anyLong(), anyString(), anyString(), anyList());
    }

    @Test
    void queryWithoutTokensAddsNothingAndLogsNothing() {
        cosineReturns(cosines(2));
        queryTokens(List.of());
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.2, 0.1});

        assertThat(service(true, true).search(SESSION, QUERY, K)).hasSize(2);
        verify(repository, never()).findTokens(anyLong(), anyString(), anyString());
        assertThat(messages()).noneMatch(m -> m.contains("fallback"));
    }

    @Test
    void rerankFailureFallsBackToTheCosineOrderOfC() {
        cosineReturns(cosines(7));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L), List.of(bm(1)));
        when(reranker.rerank(eq(QUERY), anyList())).thenThrow(new RerankUnavailableException("timeout"));

        List<RagHit> result = service(true, true).search(SESSION, QUERY, K);

        assertThat(rerankedDocuments()).hasSize(8);
        assertThat(result).containsExactlyElementsOf(cosines(5));
        assertThat(messages()).anyMatch(m -> m.contains("material rerank fallback: timeout"));
    }

    @Test
    void rerankScoreCountMismatchFallsBackToTheCosineOrderOfC() {
        cosineReturns(cosines(3));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L, 102L), List.of(bm(1), bm(2)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {9, 8, 7});   // 3 scores for 5 docs

        List<RagHit> result = service(true, true).search(SESSION, QUERY, K);

        assertThat(result).containsExactlyElementsOf(cosines(3));
        assertThat(messages()).anyMatch(m -> m.contains("material rerank fallback: size"));
    }

    @Test
    void fortyCandidatesGoInOneRerankRequestAndTheResultIsFive() {
        cosineReturns(cosines(20));
        queryTokens(List.of("큐"));
        List<Long> ids = IntStream.range(0, 20).mapToObj(i -> 200L + i).toList();
        bm25Returns(ids, IntStream.range(0, 20).mapToObj(RagSearchServiceHybridTest::bm).toList());
        double[] scores = new double[40];
        for (int i = 0; i < 40; i++) {
            scores[i] = i;   // the last BM25-only chunks score highest
        }
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(scores);

        List<RagHit> result = service(true, true).search(SESSION, QUERY, K);

        verify(reranker, times(1)).rerank(eq(QUERY), anyList());
        assertThat(rerankedDocuments()).hasSize(40);
        assertThat(result).extracting(RagHit::filename)
                .containsExactly("b19.pdf", "b18.pdf", "b17.pdf", "b16.pdf", "b15.pdf");
    }

    @Test
    void hybridOffNeverCallsTheTokenizer() {
        cosineReturns(cosines(3));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.3});

        assertThat(service(true, false).search(SESSION, QUERY, K)).extracting(RagHit::filename)
                .containsExactly("c2.pdf", "c1.pdf", "c0.pdf");
        verifyNoInteractions(tokenizer);
    }

    @Test
    void rerankOffIsPlainCosineWithoutTokenizer() {
        cosineReturns(cosines(5));

        assertThat(service(false, true).search(SESSION, QUERY, K)).containsExactlyElementsOf(cosines(5));
        verify(repository).findNearest(SESSION, MODEL, vector, K);
        verifyNoInteractions(tokenizer, reranker);
    }

    @Test
    void finalKIsCappedByTheContextSetting() {
        cosineReturns(cosines(8));
        queryTokens(List.of());
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {8, 7, 6, 5, 4, 3, 2, 1});
        RagSearchService three = new RagSearchService(ai, repository, reranker,
                new RagRerankProperties(true, 20, Duration.ofSeconds(3), 2), tokenizer,
                new RagHybridProperties(true, 20, Duration.ofSeconds(1), Duration.ofSeconds(30), null),
                new RagContextProperties(3), version);

        assertThat(three.search(SESSION, QUERY, 9)).containsExactlyElementsOf(cosines(3));
        assertThat(service(true, true).search(SESSION, QUERY, 9)).containsExactlyElementsOf(cosines(5));
    }

    @Test
    void fallbackLogsNeverContainQueryOrChunkText() {
        cosineReturns(cosines(3));
        when(tokenizer.tokenize(anyList(), any())).thenThrow(new TokenizeUnavailableException("status"));
        when(reranker.rerank(eq(QUERY), anyList())).thenThrow(new RerankUnavailableException("status"));

        service(true, true).search(SESSION, QUERY, K);

        assertThat(messages()).hasSize(2)
                .noneMatch(m -> m.contains("SECRET-QUERY") || m.contains("content"));
    }

    @Test
    void hybridFallbackLogIsThrottledPerReason() {
        cosineReturns(cosines(3));
        when(tokenizer.tokenize(anyList(), any())).thenThrow(new TokenizeUnavailableException("connect"));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {3, 2, 1});
        RagSearchService service = service(true, true);

        for (int i = 0; i < 5; i++) {
            service.search(SESSION, QUERY, K);
        }

        assertThat(messages()).filteredOn(m -> m.contains("tokenize-connect")).hasSize(1);
    }

    @Test
    void unionDeduplicatesByFilePageAndContent() {
        RagHit a = new RagHit("a.pdf", 1, "same", 0.9);
        RagHit sameText = new RagHit("a.pdf", 1, "same", 0.9);
        RagHit otherPage = new RagHit("a.pdf", 2, "same", 0.4);

        assertThat(RagSearchService.union(List.of(a), List.of(sameText, otherPage))).containsExactly(a, otherPage);
    }

    // ---- per-session BM25 index cache ----

    @Test
    void unchangedFingerprintReusesTheIndexWithoutReloadingTokens() {
        cosineReturns(cosines(2));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L), List.of(bm(1)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.3});
        RagSearchService service = service(true, true);

        service.search(SESSION, QUERY, K);
        List<RagHit> second = service.search(SESSION, QUERY, K);

        assertThat(second.getFirst()).isEqualTo(bm(1));
        verify(repository, times(2)).tokenFingerprint(SESSION, MODEL, TOKENIZER);
        verify(repository, times(1)).findTokens(SESSION, MODEL, TOKENIZER);
    }

    @Test
    void changedFingerprintRebuildsTheIndex() {
        cosineReturns(cosines(2));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L), List.of(bm(1)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.3});
        RagSearchService service = service(true, true);
        service.search(SESSION, QUERY, K);

        // a material was indexed: chunk 102 now has tokens too
        bm25Returns(List.of(101L, 102L), List.of(bm(1), bm(2)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.3, 0.4});
        List<RagHit> after = service.search(SESSION, QUERY, K);

        verify(repository, times(2)).findTokens(SESSION, MODEL, TOKENIZER);
        assertThat(after.getFirst()).isEqualTo(bm(2));
    }

    @Test
    void indexesAreKeptPerSessionModelAndTokenizer() {
        cosineReturns(cosines(2));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L), List.of(bm(1)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.3});
        RagSearchService service = service(true, true);
        service.search(SESSION, QUERY, K);

        when(tokenizer.tokenize(eq(List.of(QUERY)), any())).thenReturn(
                new TokenizeClient.Result("kiwi-r2", List.of(List.of("큐"))));
        when(repository.tokenFingerprint(SESSION, MODEL, "kiwi-r2")).thenReturn(new TokenFingerprint(2, "r2"));
        when(repository.findTokens(SESSION, MODEL, "kiwi-r2")).thenReturn(List.of(new ChunkTokens(101, List.of("큐"))));
        service.search(SESSION, QUERY, K);

        verify(repository).findTokens(SESSION, MODEL, "kiwi-r2");
    }

    @Test
    void hiddenMaterialNeverLeaksEvenFromAStaleIndex() {
        cosineReturns(cosines(2));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L, 102L), List.of(bm(1), bm(2)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.9, 0.3});
        RagSearchService service = service(true, true);
        assertThat(service.search(SESSION, QUERY, K).getFirst()).isEqualTo(bm(1));

        // b1's material is hidden. Worst case: the fingerprint has not moved yet, so the cached index still yields
        // 101; findByIds (visibility filter) no longer returns it, so it cannot reach the results.
        when(repository.findByIds(SESSION, MODEL, vector, List.of(101L, 102L))).thenReturn(List.of(bm(2)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.9});
        List<RagHit> stale = service.search(SESSION, QUERY, K);

        assertThat(stale).doesNotContain(bm(1)).first().isEqualTo(bm(2));
        verify(repository, times(1)).findTokens(SESSION, MODEL, TOKENIZER);
    }

    @Test
    void hidingAMaterialChangesTheFingerprintAndRebuilds() {
        cosineReturns(cosines(2));
        queryTokens(List.of("큐"));
        bm25Returns(List.of(101L, 102L), List.of(bm(1), bm(2)));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.9, 0.3});
        RagSearchService service = service(true, true);
        service.search(SESSION, QUERY, K);

        bm25Returns(List.of(102L), List.of(bm(2)));   // 101 left the visible set
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.1, 0.2, 0.9});
        List<RagHit> after = service.search(SESSION, QUERY, K);

        verify(repository, times(2)).findTokens(SESSION, MODEL, TOKENIZER);
        assertThat(after).doesNotContain(bm(1));
        verify(repository).findByIds(SESSION, MODEL, vector, List.of(102L));
    }

    @Test
    void everyQueryTokenizeResponseUpdatesTheSharedTokenizerVersion() {
        cosineReturns(cosines(2));
        queryTokens(List.of());   // even a query whose tokens are all dropped tells the version
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.2, 0.1});

        service(true, true).search(SESSION, QUERY, K);

        assertThat(version.current()).isEqualTo(TOKENIZER);
    }

    @Test
    void sameCountWithDifferentChunkIdsRebuilds() {
        // {1,4,5} and {2,3,5} share count, max and sum; the md5 fingerprint tells them apart
        cosineReturns(cosines(2));
        queryTokens(List.of("큐"));
        when(repository.tokenFingerprint(SESSION, MODEL, TOKENIZER))
                .thenReturn(new TokenFingerprint(3, Bm25IndexCacheTest.digest(TOKENIZER, 1, 4, 5)))
                .thenReturn(new TokenFingerprint(3, Bm25IndexCacheTest.digest(TOKENIZER, 2, 3, 5)));
        when(repository.findTokens(SESSION, MODEL, TOKENIZER)).thenReturn(List.of(new ChunkTokens(1, List.of("큐"))));
        when(reranker.rerank(eq(QUERY), anyList())).thenReturn(new double[] {0.2, 0.1});
        RagSearchService service = service(true, true);

        service.search(SESSION, QUERY, K);
        service.search(SESSION, QUERY, K);

        verify(repository, times(2)).findTokens(SESSION, MODEL, TOKENIZER);
    }
}
