package com.my.tutipal_back.rag.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Hybrid candidates (tutipal.rag.hybrid, docs/PT-86_RAG_EVAL.md 34-35절): Kiwi morpheme BM25 top N over the session's
 * chunk tokens, added to the cosine candidates before the rerank. Only used while tutipal.rag.rerank.enabled is true
 * (without a rerank the union would just be the cosine order, so the tokenize call is skipped).
 *
 * @param enabled          BM25 candidate expansion on/off
 * @param bm25Candidates   B: BM25 top N (score &gt; 0). Clamped to 1..32 so C (&le; 32) + B fits one rerank request (&le; 64)
 * @param tokenizeTimeout  whole /v1/tokenize wait for the query on the chat path; over it = cosine candidates only
 * @param indexTimeout     whole /v1/tokenize wait for one chunk batch (indexing and backfill)
 * @param backfill         background filling of chunks without (current) tokens
 */
@ConfigurationProperties("tutipal.rag.hybrid")
public record RagHybridProperties(boolean enabled, int bm25Candidates, Duration tokenizeTimeout, Duration indexTimeout,
                                  Backfill backfill) {

    public static final int MAX_BM25_CANDIDATES = 32;
    private static final Duration DEFAULT_TOKENIZE_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration DEFAULT_INDEX_TIMEOUT = Duration.ofSeconds(30);

    /**
     * @param enabled   run the backfill job (only while hybrid is enabled and the AI node address is set)
     * @param batchSize chunks per /v1/tokenize call (1..64)
     * @param maxBatches batches per run, so one run never holds the scheduler thread for long
     */
    public record Backfill(boolean enabled, int batchSize, int maxBatches) {
        public Backfill {
            batchSize = Math.clamp(batchSize, 1, 64);
            maxBatches = Math.max(1, maxBatches);
        }
    }

    public RagHybridProperties {
        bm25Candidates = Math.clamp(bm25Candidates, 1, MAX_BM25_CANDIDATES);
        tokenizeTimeout = positive(tokenizeTimeout, DEFAULT_TOKENIZE_TIMEOUT);
        indexTimeout = positive(indexTimeout, DEFAULT_INDEX_TIMEOUT);
        if (backfill == null) {
            backfill = new Backfill(true, 64, 8);
        }
    }

    private static Duration positive(Duration value, Duration fallback) {
        return value == null || value.isZero() || value.isNegative() ? fallback : value;
    }
}
