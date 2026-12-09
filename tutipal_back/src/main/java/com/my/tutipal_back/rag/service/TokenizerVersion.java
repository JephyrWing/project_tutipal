package com.my.tutipal_back.rag.service;

import java.time.Duration;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The tokenizer version the AI node returns now, learned from every /v1/tokenize response (chat query, indexing,
 * backfill, version probe). The backfill uses it to find chunks whose stored tokens are stale; when the AI node is
 * upgraded to a new tokenizer while Spring keeps running, the next response of any kind moves it, and an idle
 * backfill re-probes once the last observation is older than {@link #PROBE_AFTER}.
 */
@Component
public class TokenizerVersion {

    static final Duration PROBE_AFTER = Duration.ofMinutes(10);

    private final LongSupplier clock;
    private volatile String current;
    private volatile long observedAt;

    @Autowired
    public TokenizerVersion() {
        this(System::nanoTime);
    }

    TokenizerVersion(LongSupplier clock) {
        this.clock = clock;
    }

    /** Records a version seen in a tokenize response. */
    public void observe(String version) {
        if (version != null && !version.isBlank()) {
            current = version;
            observedAt = clock.getAsLong();
        }
    }

    /** Last seen version, or null before the first response. */
    public String current() {
        return current;
    }

    /** True when nothing was seen yet, or the last observation is older than {@link #PROBE_AFTER}. */
    boolean probeDue() {
        return current == null || clock.getAsLong() - observedAt >= PROBE_AFTER.toNanos();
    }
}
