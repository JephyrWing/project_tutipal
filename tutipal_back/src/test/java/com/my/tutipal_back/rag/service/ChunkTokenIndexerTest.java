package com.my.tutipal_back.rag.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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

    private final List<String> events = new ArrayList<>();
    private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
    private final TokenizerVersion version = new TokenizerVersion(clock::get);
    private final RecordingTransactionManager tx = new RecordingTransactionManager(events);

    /** Transaction manager without a database: records begin (with propagation) / commit / rollback in order. */
    static final class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        private final List<String> events;

        RecordingTransactionManager(List<String> events) {
            this.events = events;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            events.add("begin:" + (definition.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                    ? "requires_new" : "required"));
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            events.add("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            events.add("rollback");
        }
    }

    private ChunkTokenIndexer indexer(boolean hybrid, int batch, int maxBatches) {
        return new ChunkTokenIndexer(repository, client, new RagHybridProperties(hybrid, 20, Duration.ofSeconds(1),
                Duration.ofSeconds(30), new RagHybridProperties.Backfill(true, batch, maxBatches)), tx, version);
    }

    private static List<ChunkText> chunks(int from, int n) {
        return IntStream.range(from, from + n).mapToObj(i -> new ChunkText(i, "SECRET chunk " + i)).toList();
    }

    /** The fake AI node: one token list per text, ["t<i>"] where i is the position in the call. */
    private void tokenizerAnswers(String version) {
        when(client.tokenize(anyList(), any())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            events.add("tokenize");
            return new TokenizeClient.Result(version,
                    IntStream.range(0, texts.size()).mapToObj(i -> List.of("t" + i)).toList());
        });
        when(repository.updateTokens(anyList(), anyString())).thenAnswer(inv -> {
            events.add("update");
            return ((List<?>) inv.getArgument(0)).size();
        });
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
                new RagHybridProperties.Backfill(false, 64, 8)), tx, version).scheduledBackfill();

        verifyNoInteractions(repository);
    }

    @Test
    void afterRestartTheBackfillProbesTheVersionThenFindsMissingAndStaleTokens() {
        tokenizerAnswers(V1);
        when(repository.findChunksNeedingTokens(eq(V1), eq(2))).thenReturn(chunks(3, 2), List.of());
        ChunkTokenIndexer indexer = indexer(true, 2, 8);

        assertThat(indexer.backfill()).isEqualTo(2);

        verify(client).tokenize(List.of(ChunkTokenIndexer.VERSION_PROBE), Duration.ofSeconds(30));
        assertThat(indexer.currentTokenizer()).isEqualTo(V1);
        // never the NULL-only query: stale tokens of an older version are found from the first run on
        verify(repository, never()).findChunksNeedingTokens(isNull(), anyInt());
        verify(repository, times(2)).findChunksNeedingTokens(V1, 2);
    }

    @Test
    void everyChunkWithOldVersionTokensAfterRestartIsRefreshed() {
        // all chunks carry kiwi-r0 tokens, none is NULL; the AI node now answers V1
        tokenizerAnswers(V1);
        when(repository.findChunksNeedingTokens(isNull(), anyInt())).thenReturn(List.of());
        when(repository.findChunksNeedingTokens(eq(V1), anyInt())).thenReturn(chunks(1, 3), List.of());

        assertThat(indexer(true, 64, 8).backfill()).isEqualTo(3);
        verify(repository).updateTokens(anyList(), eq(V1));
    }

    @Test
    void failedVersionProbeEndsTheRunAndTheNextRunProbesAgain() {
        when(client.tokenize(eq(List.of(ChunkTokenIndexer.VERSION_PROBE)), any()))
                .thenThrow(new TokenizeUnavailableException("connect"))
                .thenReturn(new TokenizeClient.Result(V1, List.of(List.of("버전", "확인"))));
        when(repository.findChunksNeedingTokens(any(), anyInt())).thenReturn(List.of());
        ChunkTokenIndexer indexer = indexer(true, 64, 8);

        indexer.scheduledBackfill();
        verify(repository, never()).findChunksNeedingTokens(any(), anyInt());
        assertThat(indexer.currentTokenizer()).isNull();

        indexer.scheduledBackfill();
        assertThat(indexer.currentTokenizer()).isEqualTo(V1);
        verify(repository).findChunksNeedingTokens(V1, 64);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("chunk tokens backfill failed: connect");
    }

    @Test
    void oneBackfillRunIsBoundedByMaxBatches() {
        tokenizerAnswers(V1);
        when(repository.findChunksNeedingTokens(any(), anyInt())).thenReturn(chunks(1, 2));

        assertThat(indexer(true, 2, 3).backfill()).isEqualTo(6);
        verify(client, times(4)).tokenize(anyList(), any());   // probe + 3 batches
    }

    @Test
    void aNewTokenizerVersionMakesOlderTokensStale() {
        when(repository.updateTokens(anyList(), anyString())).thenReturn(1);
        when(client.tokenize(anyList(), any()))
                .thenReturn(new TokenizeClient.Result(V1, List.of(List.of("a"))))
                .thenReturn(new TokenizeClient.Result(V1, List.of(List.of("a"))))
                .thenReturn(new TokenizeClient.Result("kiwi-r2", List.of(List.of("a"))));
        when(repository.findChunksNeedingTokens(any(), anyInt())).thenReturn(chunks(1, 1));
        ChunkTokenIndexer indexer = indexer(true, 1, 2);

        indexer.backfill();

        verify(repository, times(2)).findChunksNeedingTokens(V1, 1);
        assertThat(indexer.currentTokenizer()).isEqualTo("kiwi-r2");
        verify(repository).updateTokens(anyList(), eq("kiwi-r2"));
    }

    @Test
    void eachBatchWriteRunsInItsOwnNewTransactionAndTheAiCallOutsideAny() {
        tokenizerAnswers(V1);

        indexer(true, 2, 8).tokenize(chunks(1, 3));

        assertThat(events).containsExactly(
                "tokenize", "begin:requires_new", "update", "commit",
                "tokenize", "begin:requires_new", "update", "commit");
    }

    @Test
    void afterCommitListenerWritesInAFreshTransactionNotTheEndedIndexingOne() {
        when(repository.findUntokenizedChunks(42L)).thenReturn(chunks(1, 2));
        tokenizerAnswers(V1);
        ChunkTokenIndexer indexer = indexer(true, 64, 8);

        // the indexing transaction: the listener runs from its afterCommit callback, like @TransactionalEventListener
        new TransactionTemplate(tx).executeWithoutResult(status -> {
            events.add("index");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    indexer.onMaterialIndexed(new MaterialIndexed(7L, 42L));
                }
            });
        });

        assertThat(events).containsExactly("begin:required", "index", "commit",
                "tokenize", "begin:requires_new", "update", "commit");
    }

    @Test
    void failedWriteRollsBackOnlyItsBatch() {
        tokenizerAnswers(V1);
        doThrow(new IllegalStateException("db")).when(repository).updateTokens(anyList(), anyString());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> indexer(true, 64, 8).tokenize(chunks(1, 2)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(events).containsExactly("tokenize", "begin:requires_new", "rollback");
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

    // ---- AI node upgraded to a new tokenizer while Spring keeps running (Codex r2) ----

    @Test
    void idleBackfillReprobesAfterTenMinutesAndRefreshesChunksOfTheOldVersion() {
        when(repository.updateTokens(anyList(), anyString())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        when(client.tokenize(anyList(), any())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            String v = clock.get() < Duration.ofMinutes(10).toNanos() ? V1 : "kiwi-r2";   // upgrade at t = 10 min
            return new TokenizeClient.Result(v, texts.stream().map(t -> List.of("a")).toList());
        });
        when(repository.findChunksNeedingTokens(eq(V1), anyInt())).thenReturn(List.of());
        when(repository.findChunksNeedingTokens(eq("kiwi-r2"), anyInt())).thenReturn(chunks(1, 3), List.of());
        ChunkTokenIndexer indexer = indexer(true, 64, 8);

        assertThat(indexer.backfill()).isZero();          // everything current for V1
        clock.addAndGet(Duration.ofMinutes(5).toNanos());
        assertThat(indexer.backfill()).isZero();          // idle, last probe 5 min ago: no re-probe
        verify(client, times(1)).tokenize(eq(List.of(ChunkTokenIndexer.VERSION_PROBE)), any());

        clock.addAndGet(Duration.ofMinutes(6).toNanos()); // AI node upgraded meanwhile; probe is due
        assertThat(indexer.backfill()).isEqualTo(3);

        assertThat(indexer.currentTokenizer()).isEqualTo("kiwi-r2");
        verify(repository).updateTokens(anyList(), eq("kiwi-r2"));
    }

    @Test
    void aVersionSeenOnTheSearchPathIsUsedByTheNextBackfillWithoutAProbe() {
        tokenizerAnswers("kiwi-r2");
        version.observe(V1);
        ChunkTokenIndexer indexer = indexer(true, 64, 8);
        version.observe("kiwi-r2");                       // e.g. RagSearchService saw the upgrade in a chat query
        when(repository.findChunksNeedingTokens(eq("kiwi-r2"), anyInt())).thenReturn(chunks(1, 2), List.of());

        assertThat(indexer.backfill()).isEqualTo(2);
        verify(client, never()).tokenize(eq(List.of(ChunkTokenIndexer.VERSION_PROBE)), any());
        verify(repository, never()).findChunksNeedingTokens(eq(V1), anyInt());
    }

    @Test
    void indexingResponsesAlsoUpdateTheVersion() {
        when(repository.findUntokenizedChunks(42L)).thenReturn(chunks(1, 1));
        tokenizerAnswers("kiwi-r3");

        indexer(true, 64, 8).onMaterialIndexed(new MaterialIndexed(7L, 42L));

        assertThat(version.current()).isEqualTo("kiwi-r3");
    }
}
