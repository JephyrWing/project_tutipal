package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.org.OrgCsv.CsvException;
import com.my.tutipal_back.org.OrgCsv.CsvRecord;

/** PT-136 RFC 4180 reader / writer: quoting, line endings, strict UTF-8 (BOM optional), formula neutralization. */
class OrgCsvTest {

    @Test
    void parsesPlainAndQuotedCellsAcrossLineEndings() throws Exception {
        List<CsvRecord> records = OrgCsv.parse("a,b,c\r\n\"x, y\",\"he said \"\"hi\"\"\",\n\"multi\nline\",2,3\r4,5,6",
                100);
        assertThat(records).extracting(CsvRecord::cells).containsExactly(
                List.of("a", "b", "c"),
                List.of("x, y", "he said \"hi\"", ""),
                List.of("multi\nline", "2", "3"),
                List.of("4", "5", "6"));
        // the multi-line record starts on line 3; the next one on line 5 (CR alone ends a line too)
        assertThat(records).extracting(CsvRecord::line).containsExactly(1, 2, 3, 5);
    }

    @Test
    void trailingNewlineIsOptionalAndBlankRecordsAreSkippedButCounted() throws Exception {
        assertThat(OrgCsv.parse("a,b\n", 10)).hasSize(1);
        assertThat(OrgCsv.parse("a,b", 10)).hasSize(1);
        List<CsvRecord> withBlank = OrgCsv.parse("a\n\n,\nb", 10);
        assertThat(withBlank).extracting(CsvRecord::cells).containsExactly(List.of("a"), List.of("b"));
        assertThat(withBlank).extracting(CsvRecord::line).containsExactly(1, 4);
        assertThat(OrgCsv.parse("", 10)).isEmpty();
        assertThat(OrgCsv.parse("\"\"", 10)).isEmpty();
    }

    @Test
    void rejectsBrokenQuoting() {
        assertThatThrownBy(() -> OrgCsv.parse("a,\"open\nstill open", 10)).isInstanceOf(CsvException.class)
                .hasMessageContaining("1번째 줄").hasMessageContaining("닫히지");
        assertThatThrownBy(() -> OrgCsv.parse("a,\"x\"y", 10)).isInstanceOf(CsvException.class)
                .hasMessageContaining("닫는 따옴표");
        assertThatThrownBy(() -> OrgCsv.parse("a\nb\"c", 10)).isInstanceOf(CsvException.class)
                .hasMessageContaining("2번째 줄");
    }

    @Test
    void failsPastTheRecordLimitInsteadOfDroppingTheRest() throws Exception {
        assertThatThrownBy(() -> OrgCsv.parse("1\n2\n3\n", 2)).isInstanceOf(OrgCsv.TooManyRecords.class);
        // many blank lines do not count and do not hide later rows
        assertThat(OrgCsv.parse("1\n" + "\n".repeat(5000) + ",,\n2\n", 2)).extracting(CsvRecord::line)
                .containsExactly(1, 5003);
    }

    @Test
    void decodesStrictUtf8WithOrWithoutBom() throws Exception {
        byte[] plain = "번호,이름".getBytes(StandardCharsets.UTF_8);
        byte[] bom = ("\uFEFF" + "번호,이름").getBytes(StandardCharsets.UTF_8);
        assertThat(OrgCsv.decodeUtf8(plain)).isEqualTo("번호,이름");
        assertThat(OrgCsv.decodeUtf8(bom)).isEqualTo("번호,이름");
        // CP949 / EUC-KR bytes for "학생" are not valid UTF-8
        assertThatThrownBy(() -> OrgCsv.decodeUtf8("학생".getBytes("MS949"))).isInstanceOf(CsvException.class)
                .hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> OrgCsv.decodeUtf8(new byte[] {'a', 0, 'b'})).isInstanceOf(CsvException.class);
    }

    @Test
    void formatRoundTripsThroughParse() {
        List<String> cells = List.of("plain", "with,comma", "with \"quote\"", "line\nbreak", "", " ", "=1+1");
        String line = OrgCsv.formatRow(cells, false);
        assertThat(OrgCsv.parseRow(line)).isEqualTo(cells);
    }

    @Test
    void neutralizesFormulaPrefixesOnlyWhenAsked() {
        assertThat(OrgCsv.formatRow(List.of("=HYPERLINK(\"x\")", "+1", "-2", "@SUM(A1)", "\tx", "ok", "a=b"), true))
                .isEqualTo("\"'=HYPERLINK(\"\"x\"\")\",'+1,'-2,'@SUM(A1),'\tx,ok,a=b");
        assertThat(OrgCsv.formatRow(List.of("=1"), false)).isEqualTo("=1");
        assertThat(OrgCsv.neutralize("")).isEmpty();
        assertThat(OrgCsv.neutralize("\rcmd")).isEqualTo("'\rcmd");
    }
}
