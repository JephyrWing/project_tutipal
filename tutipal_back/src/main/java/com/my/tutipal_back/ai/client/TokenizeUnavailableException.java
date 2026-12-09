package com.my.tutipal_back.ai.client;

/**
 * Kiwi 토큰을 받을 수 없을 때 (POST /v1/tokenize). 메시지에는 사유 코드만 담고 질문·자료 조각은 담지 않는다.
 * 사유 코드: unconfigured · timeout · interrupted · connect · status · body · size · version
 */
public class TokenizeUnavailableException extends RuntimeException {

    private final String reason;

    public TokenizeUnavailableException(String reason) {
        super("tokenize unavailable: " + reason);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
