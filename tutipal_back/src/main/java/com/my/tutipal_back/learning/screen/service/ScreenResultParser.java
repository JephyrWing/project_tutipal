package com.my.tutipal_back.learning.screen.service;

import java.util.ArrayList;
import java.util.Set;

import org.springframework.http.HttpStatus;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.screen.dto.ScreenResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 모델 원문을 응답/로그에 노출하지 않고 구조만 검사한다. 의미 정확도를 보증하지 않는다. */
final class ScreenResultParser {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Set<String> WARNINGS = Set.of("insufficient_evidence", "unsupported_content");

    static ScreenResponse parse(String raw) {
        try {
            JsonNode n = JSON.readValue(raw, JsonNode.class);
            if (n == null || !n.isObject() || n.size() != 4 || !n.has("status") || !n.has("summary")
                    || !n.has("detail") || !n.has("warnings") || !n.get("status").isString()
                    || !n.get("warnings").isArray() || n.get("warnings").size() > 8) throw invalid();
            var warnings = new ArrayList<String>();
            for (JsonNode w : n.get("warnings")) {
                if (!w.isString() || !WARNINGS.contains(w.asString())) throw invalid();
                if (!warnings.contains(w.asString())) warnings.add(w.asString());
            }
            String status = n.get("status").asString();
            if ("ready".equals(status)) {
                String summary = text(n.get("summary"), 400);
                String detail = text(n.get("detail"), 6000);
                return new ScreenResponse(1, status, summary, detail, warnings, summary);
            }
            if (!Set.of("needs_confirmation", "no_text").contains(status)
                    || !n.get("summary").isNull() || !n.get("detail").isNull()) throw invalid();
            String notice = "no_text".equals(status) ? "화면에서 읽을 내용을 찾지 못했어요."
                    : "화면 내용을 정확히 확인하기 어려워요. 글자를 크게 하거나 볼 창을 다시 골라 주세요.";
            return new ScreenResponse(1, status, null, null, warnings, notice);
        } catch (JacksonException | IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static String text(JsonNode node, int max) {
        if (!node.isString()) throw invalid();
        String value = node.asString().strip();
        if (value.length() > max || value.codePoints().allMatch(ScreenResultParser::isBodyWhitespace)) throw invalid();
        return value;
    }

    private static boolean isBodyWhitespace(int codePoint) {
        // Keep Java's existing whitespace and include Unicode White_Space (NBSP, NEL, etc.).
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0x85;
    }

    private static ApiException invalid() {
        // 모델 출력 뒤 형식 실패: 기존 quota의 일반 실패(차감) 규칙을 유지한다. 503 환불로 바꾸지 않는다.
        return new ApiException(HttpStatus.BAD_GATEWAY, "화면 분석 결과를 확인하지 못했어요. 잠시 후 다시 시도해 주세요");
    }
}
