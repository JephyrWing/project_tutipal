package com.my.tutipal_back.rag.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.rag.repository.RagSearchRepository.TokenFingerprint;

/** LRU + TTL + fingerprint rules of the per-session BM25 index cache. */
public class Bm25IndexCacheTest {

    private final AtomicLong now = new AtomicLong();
    private final AtomicInteger builds = new AtomicInteger();
    private final Bm25IndexCache cache = new Bm25IndexCache(2, Duration.ofMinutes(10), now::get);

    private static final TokenFingerprint FP = new TokenFingerprint(3, digest("kiwi-r1", 1, 4, 5));

    private Supplier<Bm25> building() {
        return () -> {
            builds.incrementAndGet();
            return new Bm25(List.of(new Bm25.Doc(1, List.of("큐"))));
        };
    }

    private static Bm25IndexCache.Key key(long session) {
        return new Bm25IndexCache.Key(session, "bge-m3", "kiwi-r1");
    }

    @Test
    void sameKeyAndFingerprintIsAHit() {
        Bm25 first = cache.get(key(1), FP, building());
        Bm25 second = cache.get(key(1), FP, building());

        assertThat(second).isSameAs(first);
        assertThat(builds).hasValue(1);
    }

    @Test
    void anotherFingerprintRebuilds() {
        cache.get(key(1), FP, building());
        cache.get(key(1), new TokenFingerprint(2, digest("kiwi-r1", 1, 4)), building());

        assertThat(builds).hasValue(2);
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void entriesExpireAfterTheTtl() {
        cache.get(key(1), FP, building());
        now.addAndGet(Duration.ofMinutes(10).toNanos());
        cache.get(key(1), FP, building());

        assertThat(builds).hasValue(2);
    }

    @Test
    void leastRecentlyUsedSessionIsDroppedFirst() {
        cache.get(key(1), FP, building());
        cache.get(key(2), FP, building());
        cache.get(key(1), FP, building());      // 1 is now the most recent
        cache.get(key(3), FP, building());      // evicts 2
        assertThat(cache.size()).isEqualTo(2);
        assertThat(builds).hasValue(3);

        cache.get(key(1), FP, building());
        assertThat(builds).hasValue(3);
        cache.get(key(2), FP, building());
        assertThat(builds).hasValue(4);
    }

    @Test
    void modelAndTokenizerArePartOfTheKey() {
        cache.get(new Bm25IndexCache.Key(1, "bge-m3", "kiwi-r1"), FP, building());
        cache.get(new Bm25IndexCache.Key(1, "other", "kiwi-r1"), FP, building());
        cache.get(new Bm25IndexCache.Key(1, "bge-m3", "kiwi-r2"), FP, building());

        assertThat(builds).hasValue(3);
    }

    /** Same digest as RagSearchRepository.tokenFingerprint: md5 of "id:tokenizer" joined by ',' in id order. */
    public static String digest(String tokenizer, long... ids) {
        StringBuilder sb = new StringBuilder();
        for (long id : java.util.Arrays.stream(ids).sorted().toArray()) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(id).append(':').append(tokenizer);
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5")
                    .digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void idSetsWithTheSameCountMaxAndSumAreDifferentFingerprints() {
        TokenFingerprint a = new TokenFingerprint(3, digest("kiwi-r1", 1, 4, 5));
        TokenFingerprint b = new TokenFingerprint(3, digest("kiwi-r1", 2, 3, 5));
        assertThat(a).isNotEqualTo(b);

        cache.get(key(1), a, building());
        cache.get(key(1), b, building());
        assertThat(builds).hasValue(2);
    }

    @Test
    void retokenizingWithAnotherVersionChangesTheDigest() {
        assertThat(digest("kiwi-r1", 1, 2)).isNotEqualTo(digest("kiwi-r2", 1, 2));
        assertThat(digest("kiwi-r1", 2, 1)).isEqualTo(digest("kiwi-r1", 1, 2));
    }
}
