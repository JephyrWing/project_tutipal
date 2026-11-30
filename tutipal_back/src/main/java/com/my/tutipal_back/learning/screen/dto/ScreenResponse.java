package com.my.tutipal_back.learning.screen.dto;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;

/** PT-45 10957: 같은 프레임의 요약·상세. text는 구형 클라이언트 호환 값이다. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ScreenResponse(int schemaVersion, String status, String summary, String detail,
                             List<String> warnings, String text) {
    public ScreenResponse { warnings = List.copyOf(warnings); }
}
