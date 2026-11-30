package com.my.tutipal_back.common.exception;

import java.util.Map;

import org.springframework.http.HttpStatus;

/** 서비스 계층의 HTTP 오류. 선택 code가 없으면 기존 {status, message} 응답을 유지한다. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String message) {
        this(status, message, null);
    }

    public ApiException(HttpStatus status, String message, String code) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }

    public Map<String, Object> responseBody() {
        return code == null ? Map.of("status", status.value(), "message", getMessage())
                : Map.of("status", status.value(), "message", getMessage(), "code", code);
    }
}
