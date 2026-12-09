package com.my.tutipal_back.rag.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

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

/**
 * 자료 RAG 검색. 채택안(docs/PT-86_RAG_EVAL.md 34·35절, PM 2026-12-09): 코사인 후보 C ∪ Kiwi 형태소 BM25 후보 B →
 * cross-encoder 재순위화 → 상위 k(기본 5).
 * <ol>
 *   <li>질문 임베딩 → C = 같은 수업·같은 임베딩 모델의 코사인 상위 N(tutipal.rag.rerank.candidates), 유사도 0.5 이상.</li>
 *   <li>C가 비면 빈 목록(근거 없음 → 호출자가 일반 답변). BM25만으로는 답하지 않는다(평가의 게이트와 같음).</li>
 *   <li>tutipal.rag.hybrid.enabled 이면 AI 노드 /v1/tokenize 로 질문 토큰 → 같은 토크나이저 버전의 조각 토큰으로
 *       BM25 상위 M(점수 &gt; 0) → U = C(코사인 순) 뒤에 B에만 있는 조각(BM25 순). 실패하면 U = C.</li>
 *   <li>U를 /v1/rerank 한 번으로 점수화(최대 64개) → 점수 내림차순(같은 점수는 U 순서) 상위 k.
 *       실패하면 C의 코사인 순서 상위 k.</li>
 * </ol>
 * 운영 견고성은 평가와 일부러 다르다: 평가는 실패를 실패로 기록했지만 운영은 위처럼 물러선다. 물러설 때 로그에는
 * 단계와 사유 코드만 남기고(사유마다 1분에 한 번 + 생략 횟수) 질문·조각 원문은 남기지 않는다.
 * RagHit.similarity 는 언제나 코사인 값이다(B에만 있는 조각도 코사인을 다시 계산해 싣는다).
 * <p>
 * 일부러 @Transactional 을 걸지 않는다: 토큰화·재순위화 HTTP 를 기다리는 동안 DB 연결을 잡고 있지 않도록.
 * 저장소 호출은 각각 독립된 단일 읽기다.
 */
@Service
public class RagSearchService {

    // 검색 실패 로그의 기존 로거 이름을 유지한다.
    private static final Logger log = LoggerFactory.getLogger("com.my.tutipal_back.materials.service.MaterialService");
    private static final double MIN_SIMILARITY = 0.5;
    /** FastAPI /v1/rerank 입력 상한 (docs/AI_WORKFLOW_CONTRACT.md 3.1). 넘는 부분은 모델도 어차피 잘라 낸다. */
    private static final int MAX_QUERY_CHARS = 1000;
    private static final int MAX_DOCUMENT_CHARS = 2000;
    private static final long FALLBACK_LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final int BM25_CACHE_SESSIONS = 32;
    private static final Duration BM25_CACHE_TTL = Duration.ofMinutes(10);
    private static final String RERANK = "rerank";
    private static final String HYBRID = "hybrid";

    private final AiClient ai;
    private final RagSearchRepository repository;
    private final RerankClient reranker;
    private final RagRerankProperties rerank;
    /** null = hybrid off (constructor without tokenizer). */
    private final TokenizeClient tokenizer;
    private final RagHybridProperties hybrid;
    private final RagContextProperties context;
    /** null with the 4-argument constructor (hybrid off). */
    private final TokenizerVersion tokenizerVersion;
    /** 수업별 BM25 색인 (최대 32개 수업, 10분). 지문(조각 수와 "id:버전" 목록의 md5)이 바뀌면 다시 만든다. */
    private final Bm25IndexCache bm25Cache = new Bm25IndexCache(BM25_CACHE_SESSIONS, BM25_CACHE_TTL, System::nanoTime);
    /** 단계·사유별 {마지막 기록 시각(ns), 그 뒤 생략한 횟수}. FastAPI가 꺼져 있으면 채팅마다 실패라 로그를 묶는다. */
    private final Map<String, long[]> fallbackLog = new ConcurrentHashMap<>();

    /** The constructor Spring uses. */
    @Autowired
    public RagSearchService(AiClient ai, RagSearchRepository repository, RerankClient reranker,
                            RagRerankProperties rerank, TokenizeClient tokenizer, RagHybridProperties hybrid,
                            RagContextProperties context, TokenizerVersion tokenizerVersion) {
        this.tokenizerVersion = tokenizerVersion;
        this.ai = ai;
        this.repository = repository;
        this.reranker = reranker;
        this.rerank = rerank;
        this.tokenizer = tokenizer;
        this.hybrid = hybrid;
        this.context = context == null ? RagContextProperties.defaults() : context;
    }

    /**
     * Cosine + optional rerank only (hybrid off), adopted context size. Kept so callers written against the PT-86
     * 4-argument constructor (tests, the eval harness on other branches) still compile and keep their meaning.
     */
    public RagSearchService(AiClient ai, RagSearchRepository repository, RerankClient reranker,
                            RagRerankProperties rerank) {
        this(ai, repository, reranker, rerank, null, null, RagContextProperties.defaults(), null);
    }

    /**
     * 세션 참가자 확인은 호출자가 한다. 관련 자료를 찾지 못하거나 임베딩·검색에 실패하면 빈 목록을 반환한다.
     * 결과는 min(limit, tutipal.rag.context.max-items) 개를 넘지 않고, 항상 같은 세션·같은 임베딩 모델의 보이는 조각이다.
     */
    public List<RagHit> search(Long sessionId, String query, int limit) {
        if (!repository.hasChunks(sessionId) || query == null || query.isBlank()) {
            return List.of();
        }
        int k = Math.min(limit, context.maxItems());
        String question = query.strip();
        try {
            AiClient.EmbedResponse embedded = ai.embedWithModel(List.of(question));
            String model = embedded.model();
            String vector = AiClient.pgVector(embedded.vectors().getFirst());
            if (!rerank.enabled()) {
                return relevant(repository.findNearest(sessionId, model, vector, k));
            }
            List<RagHit> candidates = relevant(repository.findNearest(sessionId, model, vector, rerank.candidates()));
            if (candidates.isEmpty()) {
                return List.of();   // 근거 없음 → 호출자가 일반 답변으로 전환 (BM25 도 부르지 않음)
            }
            Supplier<List<RagHit>> cosine = () -> cosineTop(candidates, k, sessionId, model, vector);
            if (!reranker.isConfigured()) {
                if (candidates.size() >= rerank.minCandidates()) {
                    fallback(RERANK, "unconfigured");
                }
                return cosine.get();
            }
            List<RagHit> pool = hybridActive() ? withBm25(sessionId, model, vector, question, candidates) : candidates;
            if (pool.size() < rerank.minCandidates()) {
                return cosine.get();
            }
            return reranked(question, pool, k, cosine);
        } catch (RuntimeException e) {
            log.warn("material search failed: {}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    private boolean hybridActive() {
        return tokenizer != null && hybrid != null && hybrid.enabled();
    }

    /**
     * U = C ∪ B. Any failure in tokenizing the query or in BM25 leaves U = C (reason code logged). A query whose
     * tokens are all dropped (stopwords, symbols) or that matches no chunk simply adds nothing (no log).
     */
    private List<RagHit> withBm25(Long sessionId, String model, String vector, String question, List<RagHit> cosine) {
        TokenizeClient.Result query;
        try {
            query = tokenizer.tokenize(List.of(question), hybrid.tokenizeTimeout());
        } catch (TokenizeUnavailableException e) {
            fallback(HYBRID, "tokenize-" + e.reason());
            return cosine;
        } catch (RuntimeException e) {
            fallback(HYBRID, "tokenize-" + e.getClass().getSimpleName());
            return cosine;
        }
        if (tokenizerVersion != null) {
            tokenizerVersion.observe(query.tokenizer());   // an AI node upgrade reaches the backfill right away
        }
        try {
            List<String> terms = query.tokens().getFirst();
            if (terms.isEmpty()) {
                return cosine;
            }
            String version = query.tokenizer();
            RagSearchRepository.TokenFingerprint fingerprint = repository.tokenFingerprint(sessionId, model, version);
            if (fingerprint.count() == 0) {
                return cosine;   // no chunk of this session has current tokens yet (backfill pending)
            }
            Bm25 index = bm25Cache.get(new Bm25IndexCache.Key(sessionId, model, version), fingerprint,
                    () -> new Bm25(repository.findTokens(sessionId, model, version).stream()
                            .map(row -> new Bm25.Doc(row.id(), row.tokens()))
                            .toList()));
            // ids -> hits through findByIds, which re-applies visibility: a stale index cannot leak a hidden chunk
            List<Long> ids = index.top(terms, hybrid.bm25Candidates()).stream()
                    .map(Bm25.Scored::id)
                    .toList();
            if (ids.isEmpty()) {
                return cosine;
            }
            return union(cosine, repository.findByIds(sessionId, model, vector, ids));
        } catch (RuntimeException e) {
            fallback(HYBRID, "bm25-" + e.getClass().getSimpleName());
            return cosine;
        }
    }

    /**
     * C in cosine order, then the hits of B not already in C, in BM25 order (the eval's U). Identity is
     * file|page|content, as in the eval (RagEvalBm25.key): two rows with that same triple carry the same text.
     */
    static List<RagHit> union(List<RagHit> cosine, List<RagHit> bm25) {
        Map<String, RagHit> out = new LinkedHashMap<>();
        cosine.forEach(hit -> out.putIfAbsent(key(hit), hit));
        bm25.forEach(hit -> out.putIfAbsent(key(hit), hit));
        return new ArrayList<>(out.values());
    }

    private static String key(RagHit hit) {
        return hit.filename() + "|" + hit.page() + "|" + hit.content();
    }

    private static List<RagHit> relevant(List<RagHit> hits) {
        return hits.stream().filter(hit -> hit.similarity() >= MIN_SIMILARITY).toList();
    }

    private static List<RagHit> top(List<RagHit> hits, int limit) {
        return hits.stream().limit(Math.max(0, limit)).toList();
    }

    /**
     * 코사인 순서 상위 limit (재순위화를 건너뛰거나 실패했을 때). 후보 수 N이 limit보다 작게 설정됐으면(1~4) 후보만으로는
     * 꺼진 경로보다 출처가 적어지므로 그때만 limit 개로 한 번 더 읽는다 (같은 세션·같은 모델 조건).
     */
    private List<RagHit> cosineTop(List<RagHit> candidates, int limit, Long sessionId, String model, String vector) {
        if (rerank.candidates() >= limit) {
            return top(candidates, limit);
        }
        return top(relevant(repository.findNearest(sessionId, model, vector, limit)), limit);
    }

    private List<RagHit> reranked(String question, List<RagHit> pool, int limit, Supplier<List<RagHit>> cosine) {
        double[] scores;
        try {
            scores = reranker.rerank(truncate(question, MAX_QUERY_CHARS),
                    pool.stream().map(hit -> truncate(hit.content(), MAX_DOCUMENT_CHARS)).toList());
        } catch (RerankUnavailableException e) {
            fallback(RERANK, e.reason());
            return cosine.get();
        } catch (RuntimeException e) {
            fallback(RERANK, e.getClass().getSimpleName());
            return cosine.get();
        }
        if (scores == null || scores.length != pool.size()) {
            fallback(RERANK, "size");
            return cosine.get();
        }
        for (double score : scores) {
            if (!Double.isFinite(score)) {
                fallback(RERANK, "nonfinite");
                return cosine.get();
            }
        }
        // sorted() 는 안정 정렬이라 같은 점수는 U 순서(코사인 순 → BM25 순)를 유지한다.
        return IntStream.range(0, pool.size()).boxed()
                .sorted(Comparator.comparingDouble((Integer i) -> scores[i]).reversed())
                .limit(Math.max(0, limit))
                .map(pool::get)
                .toList();
    }

    /** 물러섬 로그: 단계·사유 코드만, 단계·사유마다 1분에 한 번 (그 사이 생략한 횟수를 함께 남김). */
    private void fallback(String stage, String reason) {
        long now = System.nanoTime();
        long[] state = fallbackLog.computeIfAbsent(stage + ":" + reason,
                r -> new long[] {now - FALLBACK_LOG_INTERVAL_NANOS, 0});
        long suppressed;
        synchronized (state) {
            if (now - state[0] < FALLBACK_LOG_INTERVAL_NANOS) {
                state[1]++;
                return;
            }
            suppressed = state[1];
            state[0] = now;
            state[1] = 0;
        }
        log.warn("material {} fallback: {} (suppressed {} since last log)", stage, reason, suppressed);
    }

    private static String truncate(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }
}
