package com.my.tutipal_back.common.support;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Whether the screen behind an SSE stream is still there (stop button, closed window, emitter timeout).
 *
 * <ul>
 *   <li>{@link #check()}: passive, reads the flag set by the emitter callbacks or a failed write. Cheap, for every
 *       delta.</li>
 *   <li>{@link #probe()}: active, writes one SSE comment line through the emitter (same write path and locking as
 *       every other event) and treats a failed write as gone. Used right before a model call (WBS 91), so a client
 *       that left while the request waited for an AiSlots seat is noticed even when no callback fired and the next
 *       15-second ping has not run yet. Screens ignore comment lines.</li>
 * </ul>
 *
 * <p>Known limit: a write only fails once the servlet container sees the closed connection. If the TCP close has
 * not reached the server yet, the write can still succeed and the gone client is noticed at the next write.
 */
public final class SseLiveness {

    /** Comment text written by {@link #probe()}. Not "ping": that one is the periodic keep-alive. */
    public static final String PROBE_COMMENT = "check";
    public static final String PING_COMMENT = "ping";

    /** One write to the client. */
    @FunctionalInterface
    public interface CommentWriter {
        void write(String comment) throws IOException;
    }

    private final AtomicBoolean gone = new AtomicBoolean(false);
    private final CommentWriter writer;
    private final Supplier<? extends RuntimeException> goneError;

    public SseLiveness(CommentWriter writer, Supplier<? extends RuntimeException> goneError) {
        this.writer = writer;
        this.goneError = goneError;
    }

    /** Liveness for an emitter: its timeout, error and completion callbacks mark the client gone at once. */
    public static SseLiveness of(SseEmitter emitter, Supplier<? extends RuntimeException> goneError) {
        SseLiveness liveness = new SseLiveness(comment -> emitter.send(SseEmitter.event().comment(comment)),
                goneError);
        emitter.onTimeout(liveness::markGone);
        emitter.onError(e -> liveness.markGone());
        emitter.onCompletion(liveness::markGone);
        return liveness;
    }

    public void markGone() {
        gone.set(true);
    }

    public boolean isGone() {
        return gone.get();
    }

    /** Throws the gone error if the client is already known to be gone. Writes nothing. */
    public void check() {
        if (gone.get()) {
            throw goneError.get();
        }
    }

    /** Writes a probe comment; throws the gone error if the client is gone or the write fails. */
    public void probe() {
        check();
        if (!write(PROBE_COMMENT)) {
            throw goneError.get();
        }
    }

    /** Periodic keep-alive comment. Returns false (and marks gone) if the write failed. */
    public boolean ping() {
        return !gone.get() && write(PING_COMMENT);
    }

    private boolean write(String comment) {
        try {
            writer.write(comment);
            return true;
        } catch (IOException | IllegalStateException e) {
            gone.set(true);
            return false;
        }
    }
}
