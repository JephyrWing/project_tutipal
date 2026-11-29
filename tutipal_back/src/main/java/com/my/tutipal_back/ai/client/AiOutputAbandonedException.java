package com.my.tutipal_back.ai.client;

/** PT-85: Agent의 variant/delta 전 수신자 중단. 모델 호출 전 포기와 별개인 정산 근거다. */
public class AiOutputAbandonedException extends RuntimeException {
    public AiOutputAbandonedException(RuntimeException cause) {
        super("AI 출력 전에 요청이 중지됐어요", cause, false, false);
    }

    public RuntimeException reason() {
        return (RuntimeException) getCause();
    }
}
