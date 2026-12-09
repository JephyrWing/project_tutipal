package com.my.tutipal_back.rag.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.my.tutipal_back.rag.repository.RagSearchRepository.TokenFingerprint;

/**
 * Per-session BM25 indexes, so a chat question does not reload every token array of the session and rebuild the
 * statistics each time. Keyed by (session, embedding model, tokenizer version); an entry is reused only while the
 * session's {@link TokenFingerprint} (one aggregate query) is unchanged and it is younger than the TTL. At most
 * {@code maxEntries} sessions are kept, least recently used dropped first.
 * <p>
 * A stale entry can never surface a hidden or deleted chunk: the index only yields chunk ids, and the search turns
 * them into hits through {@code RagSearchRepository.findByIds}, which applies the visibility filter again. The
 * fingerprint also covers visibility, so hiding a material rebuilds the entry on the next question.
 * Building runs outside the lock; two concurrent misses may both build, the last one stays (same data).
 */
final class Bm25IndexCache {

    record Key(long sessionId, String embeddingModel, String tokenizer) {
    }

    private record Entry(TokenFingerprint fingerprint, Bm25 index, long builtAt) {
    }

    private final int maxEntries;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    Bm25IndexCache(int maxEntries, Duration ttl, LongSupplier clock) {
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlNanos = ttl.toNanos();
        this.clock = clock;
    }

    Bm25 get(Key key, TokenFingerprint fingerprint, Supplier<Bm25> build) {
        synchronized (this) {
            Entry entry = entries.get(key);
            if (entry != null && entry.fingerprint().equals(fingerprint)
                    && clock.getAsLong() - entry.builtAt() < ttlNanos) {
                return entry.index();
            }
        }
        Bm25 index = build.get();
        synchronized (this) {
            entries.put(key, new Entry(fingerprint, index, clock.getAsLong()));
            while (entries.size() > maxEntries) {
                entries.remove(entries.keySet().iterator().next());
            }
        }
        return index;
    }

    synchronized int size() {
        return entries.size();
    }
}
