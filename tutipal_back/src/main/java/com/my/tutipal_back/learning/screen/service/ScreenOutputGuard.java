package com.my.tutipal_back.learning.screen.service;

import java.util.List;
import com.my.tutipal_back.learning.screen.dto.ScreenResponse;

/** Only server-confirmed class policy can permit model free text. */
final class ScreenOutputGuard {
    static final String NOTICE = "정답 숨김 설정으로 화면 설명을 표시할 수 없어요.";
    private ScreenOutputGuard() {}

    static ScreenResponse apply(ScreenResponse parsed, boolean hidden) {
        if (!hidden) return parsed;
        if ("no_text".equals(parsed.status())) {
            return new ScreenResponse(1, "no_text", null, null, List.of(), "화면에서 읽을 내용을 찾지 못했어요.");
        }
        return blocked();
    }

    static ScreenResponse blocked() {
        return new ScreenResponse(1, "needs_confirmation", null, null, List.of("unsupported_content"), NOTICE, "ANSWER_HIDDEN");
    }

    static ScreenService.ManualScreenResult manualResult(String raw, boolean hidden) {
        return new ScreenService.ManualScreenResult(hidden ? NOTICE : raw, hidden ? "ANSWER_HIDDEN" : null);
    }

    static String manual(String raw, boolean hidden) {
        return hidden ? NOTICE : raw;
    }
}
