package com.my.tutipal_back.ai.client;

/**
 * The caller left (stop button, closed window, SSE timeout) after taking an AiSlots seat but before the model was
 * called, so no model work happened. AiQuotaTicket refunds it. The caller's own exception is kept as the cause so the
 * service can rethrow it and the controller handles it exactly like any other client-gone signal.
 */
public class AiCallAbandonedException extends RuntimeException {

    public AiCallAbandonedException(RuntimeException cause) {
        super("AI 호출 전에 요청이 중지됐어요", cause, false, false);
    }

    /** The exception the caller's liveness check threw. */
    public RuntimeException reason() {
        return (RuntimeException) getCause();
    }
}
