package com.my.tutipal_back.common.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** WBS 91: probe actively writes a comment; a failed write or an emitter callback marks the client gone. */
class SseLivenessTest {

    private static final class Gone extends RuntimeException {
    }

    private final List<String> written = new ArrayList<>();

    @Test
    void probeWritesOneCheckCommentWhileTheClientIsThere() {
        SseLiveness liveness = new SseLiveness(written::add, Gone::new);

        liveness.probe();

        assertThat(written).containsExactly(SseLiveness.PROBE_COMMENT);
        assertThat(liveness.isGone()).isFalse();
    }

    @Test
    void probeThatCannotWriteMarksGoneEvenWithoutACallback() {
        SseLiveness liveness = new SseLiveness(c -> { throw new IOException("broken pipe"); }, Gone::new);

        assertThatThrownBy(liveness::probe).isInstanceOf(Gone.class);

        assertThat(liveness.isGone()).isTrue();
        assertThatThrownBy(liveness::check).isInstanceOf(Gone.class);
    }

    @Test
    void writeOnACompletedEmitterCountsAsGone() {
        SseLiveness liveness = new SseLiveness(c -> { throw new IllegalStateException("complete"); }, Gone::new);

        assertThatThrownBy(liveness::probe).isInstanceOf(Gone.class);
        assertThat(liveness.isGone()).isTrue();
    }

    @Test
    void knownGoneClientIsNotWrittenTo() {
        SseLiveness liveness = new SseLiveness(written::add, Gone::new);
        liveness.markGone();

        assertThatThrownBy(liveness::probe).isInstanceOf(Gone.class);
        assertThat(liveness.ping()).isFalse();
        assertThat(written).isEmpty();
    }

    @Test
    void checkOnlyReadsTheFlag() {
        SseLiveness liveness = new SseLiveness(written::add, Gone::new);

        liveness.check();

        assertThat(written).isEmpty();
    }

    @Test
    void failedPingMarksGone() {
        SseLiveness liveness = new SseLiveness(c -> { throw new IOException("reset"); }, Gone::new);

        assertThat(liveness.ping()).isFalse();
        assertThat(liveness.isGone()).isTrue();
    }
}
