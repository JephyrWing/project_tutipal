package com.my.tutipal_back.org;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * PT-136 작은 RFC 4180 CSV 읽기 · 쓰기 (새 라이브러리 없이).
 * <ul>
 *   <li>읽기: 쉼표 구분, 큰따옴표로 감싼 칸(안의 "" = ", 쉼표 · 줄바꿈 가능), CRLF · LF · CR 줄 끝, UTF-8(BOM 있어도 됨).
 *       잘못된 UTF-8 · NUL 문자 · 닫히지 않은 따옴표 · 따옴표 뒤 다른 글자는 {@link CsvException}.</li>
 *   <li>쓰기: 필요할 때만 따옴표로 감싸고, 스프레드시트 수식으로 읽힐 수 있는 칸(= + - @ 탭 CR 로 시작)은 앞에 ' 를 붙인다
 *       ({@link #formatRow(List, boolean)} 에 neutralize = true).</li>
 * </ul>
 */
final class OrgCsv {

    /** 레코드 하나: line = 그 레코드가 시작하는 파일 줄 번호 (1부터). */
    record CsvRecord(int line, List<String> cells) {

        boolean blank() {
            return cells.stream().allMatch(String::isBlank);
        }
    }

    static class CsvException extends Exception {

        CsvException(String message) {
            super(message);
        }
    }

    /** 빈 줄이 아닌 레코드가 상한을 넘음 (파일 뒤쪽을 조용히 버리지 않으려고 실패로 알린다). */
    static final class TooManyRecords extends CsvException {

        TooManyRecords() {
            super("too many records");
        }
    }

    private OrgCsv() {
    }

    /** 엄격한 UTF-8 해석. 맨 앞 BOM 은 뗀다. */
    static String decodeUtf8(byte[] bytes) throws CsvException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new CsvException("UTF-8 로 저장한 CSV 파일만 올릴 수 있어요 (엑셀: CSV UTF-8 형식으로 저장)");
        }
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        if (text.indexOf('\u0000') >= 0) {
            throw new CsvException("CSV 파일이 아닌 것 같아요 (NUL 문자가 있어요)");
        }
        return text;
    }

    /**
     * 전체 글을 레코드로. 마지막 줄 끝의 줄바꿈은 있어도 없어도 된다. 모든 칸이 비어 있는 레코드(빈 줄 · ",,,")는 담지 않는다
     * (줄 번호는 계속 센다). 담을 레코드가 maxRecords 를 넘으면 {@link TooManyRecords}.
     */
    static List<CsvRecord> parse(String text, int maxRecords) throws CsvException {
        List<CsvRecord> records = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        int line = 1;
        int recordLine = 1;
        int i = 0;
        int n = text.length();
        boolean any = false;
        while (i < n) {
            char c = text.charAt(i);
            if (c == '"' && cell.isEmpty()) {
                // quoted cell
                int quoteLine = line;
                i++;
                while (true) {
                    if (i >= n) {
                        throw new CsvException(quoteLine + "번째 줄: 따옴표가 닫히지 않았어요");
                    }
                    char q = text.charAt(i);
                    if (q == '"') {
                        if (i + 1 < n && text.charAt(i + 1) == '"') {
                            cell.append('"');
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    if (q == '\r') {
                        line++;
                        if (i + 1 < n && text.charAt(i + 1) == '\n') {
                            cell.append('\r');
                            i++;
                            q = '\n';
                        }
                    } else if (q == '\n') {
                        line++;
                    }
                    cell.append(q);
                    i++;
                }
                if (i < n && text.charAt(i) != ',' && text.charAt(i) != '\r' && text.charAt(i) != '\n') {
                    throw new CsvException(line + "번째 줄: 닫는 따옴표 뒤에는 쉼표나 줄바꿈이 와야 해요");
                }
                any = true;
                continue;
            }
            if (c == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
                any = true;
                i++;
                continue;
            }
            if (c == '\r' || c == '\n') {
                cells.add(cell.toString());
                cell.setLength(0);
                add(records, new CsvRecord(recordLine, List.copyOf(cells)), maxRecords);
                cells.clear();
                any = false;
                i += (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') ? 2 : 1;
                line++;
                recordLine = line;
                continue;
            }
            if (c == '"') {
                throw new CsvException(line + "번째 줄: 따옴표가 칸 중간에 있어요 (칸 전체를 따옴표로 감싸 주세요)");
            }
            cell.append(c);
            any = true;
            i++;
        }
        if (any || !cell.isEmpty()) {
            cells.add(cell.toString());
            add(records, new CsvRecord(recordLine, List.copyOf(cells)), maxRecords);
        }
        return records;
    }

    private static void add(List<CsvRecord> records, CsvRecord record, int maxRecords) throws TooManyRecords {
        if (record.blank()) {
            return;
        }
        if (records.size() >= maxRecords) {
            throw new TooManyRecords();
        }
        records.add(record);
    }

    /** 한 줄(줄바꿈 없이). neutralize = true 면 수식 주입을 막는다 (사람에게 내려 주는 파일). */
    static String formatRow(List<String> cells, boolean neutralize) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String value = cells.get(i) == null ? "" : cells.get(i);
            if (neutralize) {
                value = neutralize(value);
            }
            if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0
                    || value.indexOf('\r') >= 0 || (!value.isEmpty() && value.isBlank())) {
                sb.append('"').append(value.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(value);
            }
        }
        return sb.toString();
    }

    /** = + - @ 탭 CR 로 시작하면 ' 를 앞에 붙인다 (OWASP CSV injection). */
    static String neutralize(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + value;
        }
        return value;
    }

    /** 레코드 하나만 담긴 줄을 다시 읽는다 (저장해 둔 미리보기 행). */
    static List<String> parseRow(String line) {
        try {
            List<CsvRecord> records = parse(line, 1);
            if (records.size() != 1) {
                throw new IllegalStateException("stored import row is not one record");
            }
            return records.getFirst().cells();
        } catch (CsvException e) {
            throw new IllegalStateException("stored import row is not valid CSV", e);
        }
    }
}
