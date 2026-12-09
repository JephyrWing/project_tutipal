package com.my.tutipal_back.rag.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import com.my.tutipal_back.ai.client.TokenizeClient;
import com.my.tutipal_back.ai.client.TokenizeUnavailableException;
import com.my.tutipal_back.materials.service.MaterialIndexed;
import com.my.tutipal_back.rag.config.RagHybridProperties;
import com.my.tutipal_back.rag.repository.RagSearchRepository;
import com.my.tutipal_back.rag.repository.RagSearchRepository.ChunkText;
import com.my.tutipal_back.rag.repository.RagSearchRepository.ChunkTokens;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** Chunk tokens on indexing (after commit) and the backfill of missing / stale tokens. */
class ChunkTokenIndexerTest {

    private static final String V1 = "kiwi-0.25.1-m0.25.0-r1";

    private final RagSearchRepository repository = mock(RagSearchRepository.class);
    private final TokenizeClient client = mock(TokenizeClient.class);
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void setUp() {
        when(client.isConfigured()).thenReturn(true);
        logger = (Logger) LoggerFactory.getLogger(ChunkTokenIndexer.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    private ChunkTokenIndexer indexer(boolean hybrid, int batch, int maxBatches) {
        return new ChunkTokenIndexer(repository, client, new RagHybridProperties(hybrid, 20, Duration.ofSeconds(1),
                Duration.ofSeconds(30), new RagHybridProperties.Backfill(true, batch, maxBatches)));
    }

    private static List<ChunkText> chunks(int from, int n) {
        return IntStream.range(from, from + n).mapToObj(i -> new ChunkText(i, "SECRET chunk " + i)).toList();
    }

    /** The fake AI node: one token list per text, ["t<i>"] where i is the position in the call. */
    private void tokenizerAnswers(String version) {
        when(client.tokenize(anyList(), any())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            return new TokenizeClient.Result(version,
                    IntStream.range(0, texts.size()).mapToObj(i -> List.of("t" + i)).toList());
        });
        when(repository.updateTokens(anyList(), anyString())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void indexedMaterialChunksAreTokenizedAndStoredWithTheVersion() {
        when(repository.findUntokenizedChunks(42L)).thenReturn(chunks(1, 3));
        tokenizerAnswers(V1);

        indexer(true, 64, 8).onMaterialIndexed(new MaterialIndexed(7L, 42L));

        verify(client).tokenize(eq(List.of("SECRET chunk 1", "SECRET chunk 2", "SECRET chunk 3")),
                eq(Duration.ofSeconds(30)));
        ArgumentCaptor<List<ChunkTokens>> rows = ArgumentCaptor.forClass(List.class);
        verify(repository).updateTokens(rows.capture(), eq(V1));
        assertThat(rows.getValue()).containsExactly(new ChunkTokens(1, List.of("t0")), new ChunkTokens(2, List.of("t1")),
                new ChunkTokens(3, List.of("t2")));
    }

    @Test
    void largeMaterialsAreSentInBatchesOfAtMost64() {
        when(repository.findUntokenizedChunks(42L)).thenReturn(chunks(1, 130));
        tokenizerAnswers(V1);

        int stored = indexer(true, 64, 8).tokenize(chunks(1, 130));

        assertThat(stored).isEqualTo(130);
        verify(client, times(3)).tokenize(anyList(), any());
    }

    @Test
    void tokenizeFailureOnIndexingLeavesChunksForTheBackfillAndLogsTheReasonOnly() {
        when(repository.findUntokenizedChunks(42L)).thenReturn(chunks(1, 2));
        when(client.tokenize(anyList(), any())).thenThrow(new TokenizeUnavailableException("status"));

        indexer(true, 64, 8).onMaterialIndexed(new MaterialIndexed(7L, 42L));

        verify(repository, never()).updateTokens(anyList(), anyString());
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("chunk tokens index failed: status");
    }

    @Test
    void hybridOffOrNoAddressDoesNothing() {
        indexer(false, 64, 8).onMaterialIndexed(new MaterialIndexed(7L, 42L));
        indexer(false, 64, 8).scheduledBackfill();
        when(client.isConfigured()).thenReturn(false);
        indexer(true, 64, 8).onMaterialIndexed(new MaterialIndexed(7L, 42L));
        indexer(true, 64, 8).scheduledBackfill();

        verifyNoInteractions(repository);
        verify(client, never()).tokenize(anyList(), any());
    }

    @Test
    void backfillDisabledDoesNothing() {
        new ChunkTokenIndexer(repository, client, new RagHybridProperties(true, 20, null, null,
                new RagHybridProperties.Backfill(false, 64, 8))).scheduledBackfill();

        verifyNoInteractions(repository);
    }

    @Test
    void backfillFirstAsksForMissingTokensThenForStaleVersions() {
        tokenizerAnswers(V1);
        when(repository.findChunksNeedingTokens(isNull(), eq(2))).thenReturn(chunks(1, 2));
        when(repository.findChunksNeedingTokens(eq(V1), eq(2))).thenReturn(chunks(3, 2), List.of());
        ChunkTokenIndexer indexer = indexer(true, 2, 8);

        assertThat(indexer.backfill()).isEqualTo(4);

        assertThat(indexer.currentTokenizer()).isEqualTo(V1);
        verify(repository).findChunksNeedingTokens(null, 2);
        verify(repository, times(2)).findChunksNeedingTokens(V1, 2);
        verify(repository, times(2)).updateTokens(anyList(), eq(V1));
    }

    @Test
    void oneBackfillRunIsBoundedByMaxBatches() {
        tokenizerAnswers(V1);
        when(repository.findChunksNeedingTokens(any(), anyInt())).thenReturn(chunks(1, 2));

        assertThat(indexer(true, 2, 3).backfill()).isEqualTo(6);
        verify(client, times(3)).tokenize(anyList(), any());
    }

    @Test
    void aNewTokenizerVersionMakesOlderTokensStale() {
        when(repository.updateTokens(anyList(), anyString())).thenReturn(1);
        when(client.tokenize(anyList(), any()))
                .thenReturn(new TokenizeClient.Result(V1, List.of(List.of("a"))))
                .thenReturn(new TokenizeClient.Result("kiwi-r2", List.of(List.of("a"))));
        when(repository.findChunksNeedingTokens(any(), anyInt())).thenReturn(chunks(1, 1));
        ChunkTokenIndexer indexer = indexer(true, 1, 2);

        indexer.backfill();

        verify(repository).findChunksNeedingTokens(V1, 1);
        assertThat(indexer.currentTokenizer()).isEqualTo("kiwi-r2");
        verify(repository).updateTokens(anyList(), eq("kiwi-r2"));
    }

    @Test
    void backfillFailureIsLoggedOncePerReasonWithoutChunkText() {
        when(repository.findChunksNeedingTokens(any(), anyInt())).thenReturn(chunks(1, 2));
        when(client.tokenize(anyList(), any())).thenThrow(new TokenizeUnavailableException("connect"));
        ChunkTokenIndexer indexer = indexer(true, 64, 8);

        for (int i = 0; i < 5; i++) {
            indexer.scheduledBackfill();
        }

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("chunk tokens backfill failed: connect");
        verify(repository, never()).updateTokens(anyList(), anyString());
    }
}
