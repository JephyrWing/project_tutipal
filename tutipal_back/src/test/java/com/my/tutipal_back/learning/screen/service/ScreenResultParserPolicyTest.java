package com.my.tutipal_back.learning.screen.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import tools.jackson.databind.json.JsonMapper;

class ScreenResultParserPolicyTest {
    private static final JsonMapper FIXTURES = JsonMapper.builder().build();
    private static final String READY = "{\"status\":\"ready\",\"summary\":\"요약\",\"detail\":\"설명\",\"warnings\":[]}";

    @ParameterizedTest
    @ValueSource(strings = {"status", "summary", "detail", "warnings"})
    void rejectsDuplicateMembersEvenWhenValuesAgree(String field) {
        String value = switch (field) {
            case "status" -> "\"ready\"";
            case "summary" -> "\"요약\"";
            case "detail" -> "\"설명\"";
            default -> "[]";
        };
        rejects("{\"" + field + "\":" + value + "," + READY.substring(1));
    }

    @Test
    void rejectsEscapedEquivalentKeyBeforeTreeCanOverwriteIt() {
        rejects(READY.replace("\"summary\":", "\"\\u0073ummary\":\"PRIVATE_MODEL_TEXT\",\"summary\":"));
    }

    @Test
    void lastValidStatusDoesNotMakeDuplicateStatusAcceptable() {
        rejects(READY.replace("\"status\":\"ready\"", "\"status\":\"needs_confirmation\",\"status\":\"ready\""));
    }

    static Stream<Arguments> blankBodies() {
        // Unicode White_Space (25) plus Java's pre-existing U+001C..U+001F whitespace.
        int[] codePoints = {0x09,0x0a,0x0b,0x0c,0x0d,0x20,0x85,0xa0,0x1680,
                0x2000,0x2001,0x2002,0x2003,0x2004,0x2005,0x2006,0x2007,0x2008,0x2009,0x200a,
                0x2028,0x2029,0x202f,0x205f,0x3000,0x1c,0x1d,0x1e,0x1f};
        return IntStream.of(codePoints).boxed().flatMap(cp -> Stream.of("summary", "detail")
                .map(field -> Arguments.of(field + "-U+" + String.format("%04X", cp), field, cp)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("blankBodies")
    void rejectsEachBlankBodyIndependently(String id, String field, int codePoint) {
        String blank = new String(Character.toChars(codePoint)).repeat(3);
        String raw = FIXTURES.writeValueAsString(Map.of("status", "ready", "summary",
                field.equals("summary") ? blank : "요약", "detail", field.equals("detail") ? blank : "설명", "warnings", new String[0]));
        rejects(raw);
    }

    @Test
    void keepsMeaningfulTextAndEmojiJoinersWithoutUnicodeNormalization() {
        String summary = "앞\u00a0중\u0085뒤";
        String detail = "ب\u200cب \uD83D\uDC69\u200d\uD83D\uDC69\u200d\uD83D\uDC67\u200d\uD83D\uDC66";
        var result = ScreenResultParser.parse(FIXTURES.writeValueAsString(Map.of(
                "status", "ready", "summary", summary, "detail", detail, "warnings", new String[0])));
        assertThat(result.summary()).isEqualTo(summary);
        assertThat(result.detail()).isEqualTo(detail);
        assertThat(result.text()).isEqualTo(summary);
    }

    @Test
    void nonReadyNullContractIsUnchanged() {
        for (String status : new String[]{"no_text", "needs_confirmation"}) {
            var result = ScreenResultParser.parse("{\"status\":\"" + status + "\",\"summary\":null,\"detail\":null,\"warnings\":[]}");
            assertThat(result.status()).isEqualTo(status);
            assertThat(result.summary()).isNull();
            assertThat(result.detail()).isNull();
        }
    }

    private static void rejects(String raw) {
        assertThatThrownBy(() -> ScreenResultParser.parse(raw)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
            assertThat(e.getMessage()).doesNotContain("PRIVATE_MODEL_TEXT");
        });
    }
}
