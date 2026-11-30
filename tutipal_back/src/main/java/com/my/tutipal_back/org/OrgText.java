package com.my.tutipal_back.org;

import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;

/** PT-134 기관 입력 글자 정리: 앞뒤 공백 제거, 제어문자 거부, 길이 확인. */
final class OrgText {

    private OrgText() {
    }

    static String displayName(String raw) {
        return required(raw, 50, "이름은 제어문자 없이 1~50자로 입력해 주세요");
    }

    static String title(String raw) {
        return required(raw, 50, "강좌 이름은 제어문자 없이 1~50자로 입력해 주세요");
    }

    static String orgName(String raw) {
        return required(raw, 100, "기관 이름은 제어문자 없이 1~100자로 입력해 주세요");
    }

    /** 비어 있으면 null. */
    static String externalId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return required(raw, 64, "명단 번호는 제어문자 없이 64자 이하로 입력해 주세요");
    }

    private static String required(String raw, int max, String message) {
        String value = raw == null ? "" : raw.replaceAll("(?U)^\s+|\s+$", "");
        if (value.isEmpty() || value.length() > max || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, message);
        }
        return value;
    }
}
