package com.my.tutipal_back.materials.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.my.tutipal_back.ai.client.AiClient;

/**
 * slide-v1: 강의 슬라이드 PDF용 청커 (docs/RAG_PDF_PREPROCESS_FINDINGS.md 2·3번).
 * <ul>
 *   <li>쪽 맨 앞·맨 뒤의 숫자뿐인 줄(쪽 번호)은 버린다.</li>
 *   <li>쪽 머리의 짧은 번호 제목 줄("1. 신경망") 또는 "(k/n)"으로 끝나는 짧은 줄("수업 마일스톤 (2/3)")을 제목 경로로 떼어 낸다.
 *       본문에 같은 제목이 다시 나오면(OCR 글이 제목을 한 번 더 읽은 경우) 버린다.</li>
 *   <li>"(k/n)"을 뺀 제목 경로가 같은 연속 슬라이드를 한 조각으로 합친다(제목 경로 줄 + 본문, {@link #MAX_CHARS} 안에서 쪽 단위로).</li>
 *   <li>제목만 있고 본문이 없는 슬라이드와 목차 쪽은 조각을 만들지 않는다.</li>
 * </ul>
 * 조각의 쪽은 첫 쪽이다. 제목이 없는 쪽(보조 자료 등)은 쪽마다 따로, 너무 긴 본문은 char800 방식으로 자른다.
 */
final class SlideChunker {

    /** dev 측정에서 1500자에서 포화되고 더 작으면 1위 순위가 나빠졌다 (docs/RAG_LECTURE_EVAL.md 8.1절). */
    static final int MAX_CHARS = 1500;
    /** 본문(제목 경로 제외)이 이보다 짧으면 조각을 만들지 않는다. Chunker 의 최소 길이와 같다. */
    static final int MIN_BODY_CHARS = 20;
    private static final int OVERLAP = 100;
    private static final int MAX_TITLE_LINES = 3;
    private static final int MAX_TITLE_CHARS = 60;
    private static final Pattern PAGE_NUMBER = Pattern.compile("^\\d{1,4}(\\s*/\\s*\\d{1,4})?$");
    private static final Pattern TITLE = Pattern.compile("^\\d{1,2}(?:\\.\\d{1,2})*\\.?\\s+\\S.*$");
    private static final Pattern CONTINUED = Pattern.compile("\\s*[(（]\\s*\\d{1,2}\\s*/\\s*\\d{1,2}\\s*[)）]\\s*$");

    /**
     * 조각 하나와 본문을 보탠 쪽들(쪽 순서). 사이에 빠진 쪽(제목만 있는 쪽 등)은 들어가지 않는다.
     * 쪽 번호가 없는 문서(MD·TXT 등)는 null 하나.
     */
    record Span(List<Integer> pages, List<String> headingPath, String content) {
        Span {
            pages = Collections.unmodifiableList(new ArrayList<>(pages));   // null 쪽을 허용
            headingPath = List.copyOf(headingPath);
        }

        Integer firstPage() {
            return pages.getFirst();
        }
    }

    private record Slide(Integer page, List<String> titles, String key, String body) {
    }

    private SlideChunker() {
    }

    static List<Chunker.Chunk> split(List<AiClient.Page> pages) {
        return spans(pages).stream().map(s -> new Chunker.Chunk(s.firstPage(), s.headingPath(), s.content())).toList();
    }

    static List<Span> spans(List<AiClient.Page> pages) {
        return spans(pages, MAX_CHARS);
    }

    /** maxChars 는 평가에서 다른 길이를 재 볼 때만 바꾼다. */
    static List<Span> spans(List<AiClient.Page> pages, int maxChars) {
        List<Slide> slides = new ArrayList<>();
        for (AiClient.Page page : pages) {
            Slide slide = parse(page);
            if (slide != null) {
                slides.add(slide);
            }
        }
        List<Span> out = new ArrayList<>();
        int i = 0;
        while (i < slides.size()) {
            int j = i + 1;
            while (j < slides.size() && !slides.get(i).key().isEmpty() && slides.get(j).key().equals(slides.get(i).key())) {
                j++;
            }
            pack(slides.subList(i, j), maxChars, out);
            i = j;
        }
        return out;
    }

    /** 쪽 하나를 제목 경로와 본문으로 나눈다. 목차 쪽이면 null. */
    private static Slide parse(AiClient.Page page) {
        String text = page.text() == null ? "" : page.text();
        List<String> lines = new ArrayList<>();
        for (String raw : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            String line = raw.replaceAll("[ \\t\\u00A0]+", " ").strip();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        if (!lines.isEmpty() && PAGE_NUMBER.matcher(lines.getFirst()).matches()) {
            lines.removeFirst();
        }
        if (!lines.isEmpty() && PAGE_NUMBER.matcher(lines.getLast()).matches()) {
            lines.removeLast();
        }
        List<String> titles = new ArrayList<>();
        while (titles.size() < MAX_TITLE_LINES && !lines.isEmpty() && lines.getFirst().length() <= MAX_TITLE_CHARS
                && (TITLE.matcher(lines.getFirst()).matches() || CONTINUED.matcher(lines.getFirst()).find())
                && titles.stream().map(SlideChunker::norm).noneMatch(norm(lines.getFirst())::equals)) {
            titles.add(lines.removeFirst());   // 같은 제목이 다시 나오면(OCR 글의 제목) 거기서 멈추고 본문에서 지운다
        }
        List<String> titleKeys = titles.stream().map(SlideChunker::norm).toList();
        List<String> body = new ArrayList<>();
        for (String line : lines) {
            String n = norm(line);
            if (n.equals("목차") || n.equals("contents") || n.equals("목차contents") || n.equals("contents목차")) {
                return null;
            }
            if (!titleKeys.contains(n)) {
                body.add(line);
            }
        }
        List<String> path = titles.stream().map(t -> CONTINUED.matcher(t).replaceAll("")).toList();
        String key = String.join("\n", path.stream().map(SlideChunker::norm).toList());
        return new Slide(page.page(), path, key, String.join("\n", body));
    }

    /** 같은 제목 경로의 연속 슬라이드를 maxChars 안에서 쪽 단위로 묶는다. */
    private static void pack(List<Slide> group, int maxChars, List<Span> out) {
        List<String> path = group.getFirst().titles();
        String header = String.join(" > ", path);
        int room = Math.max(300, maxChars - header.length() - 1);
        List<Slide> cur = new ArrayList<>();
        int length = 0;
        for (Slide s : group) {
            if (s.body().isBlank()) {
                continue;   // 제목만 있는 슬라이드
            }
            if (s.body().length() > room) {
                emit(cur, path, header, out);
                cur.clear();
                length = 0;
                // Chunker.split 은 앞 조각 끝 OVERLAP 자를 다음 조각 앞에 붙이므로 그만큼 작게 자른다.
                for (String piece : Chunker.split(s.body(), room - OVERLAP, OVERLAP)) {
                    add(Collections.singletonList(s.page()), path, header, piece, out);
                }
                continue;
            }
            int added = cur.isEmpty() ? s.body().length() : length + 1 + s.body().length();
            if (added > room) {
                emit(cur, path, header, out);
                cur.clear();
                added = s.body().length();
            }
            cur.add(s);
            length = added;
        }
        emit(cur, path, header, out);
    }

    private static void emit(List<Slide> slides, List<String> path, String header, List<Span> out) {
        if (!slides.isEmpty()) {
            add(slides.stream().map(Slide::page).toList(), path, header,
                    String.join("\n", slides.stream().map(Slide::body).toList()), out);
        }
    }

    private static void add(List<Integer> pages, List<String> path, String header, String body, List<Span> out) {
        if (body.strip().length() < MIN_BODY_CHARS) {
            return;   // 쪽 번호·짧은 꼬리말만 남은 경우
        }
        out.add(new Span(pages, path, header.isEmpty() ? body.strip() : header + "\n" + body.strip()));
    }

    /** 공백을 지우고 소문자로. OCR 이 띄어쓰기를 다르게 읽은 제목도 같은 제목으로 본다. */
    static String norm(String s) {
        return s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
