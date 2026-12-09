package com.my.tutipal_back.rag.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.ai.client.TokenizeClient;
import com.my.tutipal_back.ai.client.TokenizeUnavailableException;
import com.my.tutipal_back.materials.service.MaterialIndexed;
import com.my.tutipal_back.rag.config.RagHybridProperties;
import com.my.tutipal_back.rag.repository.RagSearchRepository;

/**
 * Kiwi tokens of material chunks for the hybrid BM25 (material_chunks.bm25_tokens / bm25_tokenizer, V41).
 * <ul>
 *   <li><b>On indexing</b>: right after an indexing transaction commits ({@link MaterialIndexed}, AFTER_COMMIT), the
 *       new chunks of that material are tokenized in batches of up to 64. Outside the indexing transaction on
 *       purpose, so the advisory lock and DB connection are not held across the AI node call.</li>
 *   <li><b>Backfill</b>: a scheduled job fills chunks that have no tokens (indexed before V41, or the call above
 *       failed) and chunks whose tokens came from another tokenizer version than the one the AI node returns now.
 *       Each run handles at most {@code max-batches} x {@code batch-size} chunks, oldest first.</li>
 * </ul>
 * <b>Transactions</b>: the AI node call never runs inside a DB transaction; only the token UPDATE of each batch runs in
 * its own REQUIRES_NEW transaction. In an AFTER_COMMIT callback the indexing transaction's connection is still bound
 * to the thread (not auto-commit), so a plain JdbcTemplate write there would never be committed.
 * <b>Version</b>: the backfill needs the AI node's current tokenizer version ({@link TokenizerVersion}, updated by
 * every tokenize response including the chat path) to find stale tokens. Until a response has told it (e.g. right
 * after a restart) it first tokenizes one short probe text, and an idle run re-probes after 10 minutes; if a probe
 * fails the run stops and the next run probes again. Otherwise a corpus where every chunk had old-version tokens
 * would never be refreshed.
 * <p>
 * Any failure leaves the chunks without (current) tokens: they keep appearing through the cosine candidates and the
 * next backfill run retries. Logs carry counts, reason codes and the tokenizer version only, never chunk text.
 * Hidden or original-missing materials are skipped by the backfill (search never shows them); deleted materials take
 * their chunks with them.
 */
@Component
public class ChunkTokenIndexer {

    private static final Logger log = LoggerFactory.getLogger(ChunkTokenIndexer.class);
    private static final long FAILURE_LOG_INTERVAL_NANOS = Duration.ofMinutes(10).toNanos();
    /** Short fixed text whose only purpose is to learn the tokenizer version (no material text). */
    static final String VERSION_PROBE = "버전 확인";

    private final RagSearchRepository repository;
    private final TokenizeClient client;
    private final RagHybridProperties hybrid;
    /** REQUIRES_NEW: a fresh connection and commit for each token batch, never the caller's (possibly ended) one. */
    private final TransactionTemplate writes;
    /** The tokenizer version the AI node returns now (shared with the search path, which also observes it). */
    private final TokenizerVersion version;
    private final Map<String, Long> failureLoggedAt = new ConcurrentHashMap<>();

    public ChunkTokenIndexer(RagSearchRepository repository, TokenizeClient client, RagHybridProperties hybrid,
                             PlatformTransactionManager transactionManager, TokenizerVersion version) {
        this.version = version;
        this.repository = repository;
        this.client = client;
        this.hybrid = hybrid;
        this.writes = new TransactionTemplate(transactionManager);
        this.writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private boolean active() {
        return hybrid.enabled() && client.isConfigured();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onMaterialIndexed(MaterialIndexed event) {
        if (!active()) {
            return;
        }
        try {
            tokenize(repository.findUntokenizedChunks(event.materialId()));
        } catch (RuntimeException e) {
            failed("index", e);
        }
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "${tutipal.rag.hybrid.backfill.interval:PT30S}")
    void scheduledBackfill() {
        if (!active() || !hybrid.backfill().enabled()) {
            return;
        }
        try {
            int stored = backfill();
            if (stored > 0) {
                log.info("chunk tokens backfilled: stored={} tokenizer={}", stored, version.current());
            }
        } catch (RuntimeException e) {
            failed("backfill", e);
        }
    }

    /**
     * One backfill run: up to max-batches batches. Probes the version first when it is unknown; when the first query
     * finds no work and the last observed version is older than 10 minutes it probes again, so an AI node upgraded to
     * a new tokenizer is noticed without a Spring restart. Returns the number of chunks stored.
     */
    int backfill() {
        if (version.current() == null) {
            probe();   // throws when the AI node cannot answer: the run ends, the next run retries
        }
        int stored = 0;
        boolean reprobed = false;
        for (int batch = 0; batch < hybrid.backfill().maxBatches(); batch++) {
            List<RagSearchRepository.ChunkText> rows =
                    repository.findChunksNeedingTokens(version.current(), hybrid.backfill().batchSize());
            if (rows.isEmpty()) {
                if (stored == 0 && !reprobed && version.probeDue()) {
                    reprobed = true;
                    String before = version.current();
                    probe();
                    if (!version.current().equals(before)) {
                        continue;   // new version: older tokens are stale now, look again
                    }
                }
                break;
            }
            stored += tokenize(rows);
        }
        return stored;
    }

    private void probe() {
        version.observe(client.tokenize(List.of(VERSION_PROBE), hybrid.indexTimeout()).tokenizer());
    }

    /**
     * Tokenizes and stores {@code rows} in batches (at most 64 per call): the AI call outside any transaction, the
     * UPDATE of the batch in its own REQUIRES_NEW transaction. Returns the number of rows written.
     */
    int tokenize(List<RagSearchRepository.ChunkText> rows) {
        int stored = 0;
        int size = Math.min(hybrid.backfill().batchSize(), TokenizeClient.MAX_TEXTS);
        for (int from = 0; from < rows.size(); from += size) {
            List<RagSearchRepository.ChunkText> batch = rows.subList(from, Math.min(rows.size(), from + size));
            TokenizeClient.Result result = client.tokenize(
                    batch.stream().map(RagSearchRepository.ChunkText::content).toList(), hybrid.indexTimeout());
            version.observe(result.tokenizer());
            List<RagSearchRepository.ChunkTokens> tokens = new ArrayList<>(batch.size());
            for (int i = 0; i < batch.size(); i++) {
                tokens.add(new RagSearchRepository.ChunkTokens(batch.get(i).id(), result.tokens().get(i)));
            }
            Integer written = writes.execute(status -> repository.updateTokens(tokens, result.tokenizer()));
            stored += written == null ? 0 : written;
        }
        return stored;
    }

    String currentTokenizer() {
        return version.current();
    }

    /** Reason code only; the same stage and reason at most once per 10 minutes (the AI node may be off for hours). */
    private void failed(String stage, RuntimeException e) {
        String reason = e instanceof TokenizeUnavailableException t ? t.reason() : e.getClass().getSimpleName();
        String key = stage + ":" + reason;
        long now = System.nanoTime();
        Long last = failureLoggedAt.get(key);
        if (last != null && now - last < FAILURE_LOG_INTERVAL_NANOS) {
            return;
        }
        failureLoggedAt.put(key, now);
        log.warn("chunk tokens {} failed: {}", stage, reason);
    }
}
