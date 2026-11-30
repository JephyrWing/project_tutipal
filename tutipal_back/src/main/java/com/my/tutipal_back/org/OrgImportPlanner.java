package com.my.tutipal_back.org;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.tutor.TopicPrompt;
import com.my.tutipal_back.org.OrgCsv.CsvException;
import com.my.tutipal_back.org.OrgCsv.CsvRecord;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.NewMember;
import com.my.tutipal_back.org.OrgImportDtos.ImportAction;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.org.OrgStore.MemberRow;

/**
 * PT-136 CSV 를 읽고 각 줄을 지금 DB 상태와 비교해 CREATE / UPDATE / SKIP_UNCHANGED / ERROR 로 나눈다. 쓰지 않는다.
 * 미리보기와 반영(commit) 이 같은 분류를 쓴다 (반영 때 다시 분류해 미리보기 뒤의 변화를 잡는다).
 * <ul>
 *   <li>MEMBERS: external_id, display_name, role(TEACHER | STUDENT). 같은 번호가 있으면 이름만 바꿀 수 있다
 *       (역할 변경 · 빠진 사람 번호 재사용 · 기관 관리자 만들기는 ERROR).</li>
 *   <li>COURSES: external_id(강좌 번호), title, topic, teacher_external_id, student_external_ids(; 구분), weekday(1..7 또는
 *       월..일), start_time(HH:mm), duration_minutes, period_start, period_end(yyyy-MM-dd). 강좌 칸은 파일 내용으로 맞추고
 *       (빈 칸 = 값 없음), 학생은 더하기만 한다 (파일에 없는 학생을 빼지 않음).</li>
 * </ul>
 */
final class OrgImportPlanner {

    static final List<String> MEMBER_COLUMNS = List.of("external_id", "display_name", "role");
    static final List<String> COURSE_COLUMNS = List.of("external_id", "title", "topic", "teacher_external_id",
            "student_external_ids", "weekday", "start_time", "duration_minutes", "period_start", "period_end");

    private static final int DEFAULT_DURATION = 50;
    private static final int MESSAGE_MAX = 500;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("H:mm[:ss]", Locale.ROOT);

    /** 파일의 한 줄 (기준 열 순서, 앞뒤 공백 제거). structuralError 가 있으면 cells 는 원래 칸 그대로. */
    record SourceRow(int rowNumber, List<String> cells, String structuralError) {
    }

    record MemberChange(NewMember invite, Long memberId, String newName) {
    }

    /** courseId = null 이면 새 강좌. request.aiRetentionDays 는 기존 강좌 값(새 강좌는 null = 기본). */
    record CourseChange(Long courseId, String externalId, CourseRequest request, boolean fieldsChanged,
                        List<Long> addStudents) {
    }

    /**
     * baseState = 이 줄을 분류할 때 본 DB 상태(기존 명단 행 · 강좌 · 강좌 명단 · 찾은 선생님 · 학생 id)의 SHA-256. 반영 때 다시
     * 계산해 하나라도 다르면 미리보기 뒤에 바뀐 것이다 (ERROR 줄은 null).
     */
    record Planned(int rowNumber, String externalId, String label, ImportAction action, String message,
                   List<String> cells, MemberChange member, CourseChange course, String baseState) {
    }

    private final OrgStore store;
    private final OrgImportStore importStore;
    private final OrgImportProperties properties;
    private final OrgProperties orgProperties;
    private final Clock clock;

    OrgImportPlanner(OrgStore store, OrgImportStore importStore, OrgImportProperties properties,
                     OrgProperties orgProperties, Clock clock) {
        this.store = store;
        this.importStore = importStore;
        this.properties = properties;
        this.orgProperties = orgProperties;
        this.clock = clock;
    }

    static List<String> columns(ImportKind kind) {
        return kind == ImportKind.MEMBERS ? MEMBER_COLUMNS : COURSE_COLUMNS;
    }

    // ---- 파일 읽기 ----

    /** UTF-8(BOM 가능) CSV → 기준 열 순서의 줄. 머리글 · 인코딩 · 형식 · 줄 수 문제는 400. 빈 줄은 건너뛴다. */
    static List<SourceRow> read(ImportKind kind, byte[] bytes, int maxRows) {
        List<CsvRecord> records;
        try {
            records = OrgCsv.parse(OrgCsv.decodeUtf8(bytes), maxRows + 1);
        } catch (OrgCsv.TooManyRecords e) {
            throw tooManyRows(maxRows);
        } catch (CsvException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        int headerIndex = 0;
        while (headerIndex < records.size() && records.get(headerIndex).blank()) {
            headerIndex++;
        }
        if (headerIndex >= records.size()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "빈 파일이에요. 첫 줄에 머리글을 적어 주세요");
        }
        CsvRecord header = records.get(headerIndex);
        List<String> expected = columns(kind);
        int[] positions = headerPositions(header.cells(), expected);
        List<SourceRow> rows = new ArrayList<>();
        for (int r = headerIndex + 1; r < records.size(); r++) {
            CsvRecord record = records.get(r);
            if (record.blank()) {
                continue;
            }
            if (rows.size() >= maxRows) {
                throw tooManyRows(maxRows);
            }
            rows.add(toSource(record, header.cells().size(), positions));
        }
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "머리글 아래에 가져올 줄이 없어요");
        }
        return rows;
    }

    private static ApiException tooManyRows(int maxRows) {
        return new ApiException(HttpStatus.BAD_REQUEST, "한 번에 올릴 수 있는 줄은 " + maxRows + "줄까지예요");
    }

    private static int[] headerPositions(List<String> header, List<String> expected) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> unknown = new ArrayList<>();
        List<String> duplicated = new ArrayList<>();
        for (int i = 0; i < header.size(); i++) {
            String name = header.get(i).strip().toLowerCase(Locale.ROOT);
            if (name.isEmpty() && i == header.size() - 1 && i > 0) {
                continue; // trailing comma
            }
            if (!expected.contains(name)) {
                unknown.add(name.isEmpty() ? "(빈 칸)" : clip(name, 30));
            } else if (seen.putIfAbsent(name, i) != null) {
                duplicated.add(name);
            }
        }
        List<String> missing = expected.stream().filter(c -> !seen.containsKey(c)).toList();
        if (!missing.isEmpty() || !unknown.isEmpty() || !duplicated.isEmpty()) {
            StringBuilder sb = new StringBuilder("첫 줄(머리글)을 확인해 주세요.");
            if (!missing.isEmpty()) {
                sb.append(" 없는 열: ").append(String.join(", ", missing)).append('.');
            }
            if (!unknown.isEmpty()) {
                sb.append(" 모르는 열: ").append(String.join(", ", unknown.subList(0, Math.min(5, unknown.size()))))
                        .append('.');
            }
            if (!duplicated.isEmpty()) {
                sb.append(" 두 번 나온 열: ").append(String.join(", ", duplicated)).append('.');
            }
            sb.append(" 필요한 열: ").append(String.join(", ", expected));
            throw new ApiException(HttpStatus.BAD_REQUEST, clip(sb.toString(), MESSAGE_MAX));
        }
        int[] positions = new int[expected.size()];
        for (int c = 0; c < expected.size(); c++) {
            positions[c] = seen.get(expected.get(c));
        }
        return positions;
    }

    private static SourceRow toSource(CsvRecord record, int headerSize, int[] positions) {
        List<String> cells = record.cells();
        boolean extraBlank = cells.size() > headerSize
                && cells.subList(headerSize, cells.size()).stream().allMatch(String::isBlank);
        if (cells.size() != headerSize && !extraBlank) {
            return new SourceRow(record.line(), cells.stream().map(String::strip).toList(),
                    "칸 개수가 머리글과 달라요 (머리글 " + headerSize + "칸, 이 줄 " + cells.size() + "칸)");
        }
        List<String> canonical = new ArrayList<>(positions.length);
        for (int position : positions) {
            canonical.add(cells.get(position).strip());
        }
        return new SourceRow(record.line(), List.copyOf(canonical), null);
    }

    // ---- 분류 ----

    List<Planned> plan(long orgId, ImportKind kind, List<SourceRow> rows) {
        Map<String, MemberRow> members = new HashMap<>();
        for (MemberRow m : store.members(orgId, null, null)) {
            if (m.externalId() != null) {
                members.put(m.externalId(), m);
            }
        }
        return kind == ImportKind.MEMBERS ? planMembers(members, rows) : planCourses(orgId, members, rows);
    }

    private List<Planned> planMembers(Map<String, MemberRow> members, List<SourceRow> rows) {
        Map<String, Integer> firstRow = new HashMap<>();
        List<Planned> planned = new ArrayList<>();
        for (SourceRow row : rows) {
            if (row.structuralError() != null) {
                planned.add(error(row, cellOrNull(row, 0), cellOrNull(row, 1), List.of(row.structuralError())));
                continue;
            }
            List<String> errors = new ArrayList<>();
            List<String> c = row.cells();
            String externalId = requiredExternalId(c.get(0), "번호(external_id)", errors);
            String name = check(() -> OrgText.displayName(c.get(1)), errors);
            OrgRole role = role(c.get(2), errors);
            if (externalId != null) {
                Integer first = firstRow.putIfAbsent(externalId, row.rowNumber());
                if (first != null) {
                    errors.add("파일 안에 같은 번호가 또 있어요 (" + first + "행)");
                }
            }
            MemberRow existing = externalId == null ? null : members.get(externalId);
            if (existing != null && errors.isEmpty()) {
                if (existing.status() == OrgMemberStatus.REMOVED) {
                    errors.add("명단에서 뺀 사람의 번호예요. 다른 번호를 써 주세요");
                } else if (existing.orgRole() != role) {
                    errors.add("이미 " + roleName(existing.orgRole()) + "(으)로 명단에 있어요 (역할은 파일로 바꿀 수 없어요)");
                }
            }
            if (!errors.isEmpty()) {
                planned.add(error(row, externalId != null ? externalId : c.get(0), name != null ? name : c.get(1),
                        errors));
            } else if (existing == null) {
                planned.add(new Planned(row.rowNumber(), externalId, name, ImportAction.CREATE,
                        roleName(role) + " 초대 (연결 코드 발급)", c, new MemberChange(new NewMember(name, role,
                        externalId), null, null), null, fingerprint("member:new")));
            } else if (existing.displayName().equals(name)) {
                planned.add(new Planned(row.rowNumber(), externalId, name, ImportAction.SKIP_UNCHANGED, null, c,
                        null, null, memberState(existing)));
            } else {
                planned.add(new Planned(row.rowNumber(), externalId, name, ImportAction.UPDATE,
                        clip("이름: " + existing.displayName() + " → " + name, MESSAGE_MAX), c,
                        new MemberChange(null, existing.id(), name), null, memberState(existing)));
            }
        }
        return planned;
    }

    private List<Planned> planCourses(long orgId, Map<String, MemberRow> members, List<SourceRow> rows) {
        Map<Long, Course> courses = new HashMap<>();
        for (Course course : store.courses(orgId)) {
            courses.put(course.id(), course);
        }
        Map<String, Long> courseIds = importStore.courseIdsByExternalId(orgId);
        Map<Long, Set<Long>> courseMembers = importStore.courseMemberIds(orgId);
        ZoneId zone = ZoneId.of(store.org(orgId).map(OrgStore.OrgRow::timeZone).orElse("Asia/Seoul"));
        Instant now = clock.instant();
        Map<String, Integer> firstRow = new HashMap<>();
        List<Planned> planned = new ArrayList<>();
        for (SourceRow row : rows) {
            if (row.structuralError() != null) {
                planned.add(error(row, cellOrNull(row, 0), cellOrNull(row, 1), List.of(row.structuralError())));
                continue;
            }
            List<String> errors = new ArrayList<>();
            List<String> c = row.cells();
            String externalId = requiredExternalId(c.get(0), "강좌 번호(external_id)", errors);
            String title = check(() -> OrgText.title(c.get(1)), errors);
            String topic = check(() -> TopicPrompt.subject(c.get(2)), errors);
            Long teacherId = teacher(c.get(3), members, errors);
            List<Long> studentIds = students(c.get(4), members, errors);
            Integer weekday = weekday(c.get(5), errors);
            LocalTime startTime = startTime(c.get(6), errors);
            Integer duration = duration(c.get(7), errors);
            LocalDate periodStart = date(c.get(8), "period_start", errors);
            LocalDate periodEnd = date(c.get(9), "period_end", errors);
            if (c.get(5).isEmpty() != c.get(6).isEmpty()) {
                errors.add("요일(weekday)과 시작 시각(start_time)은 함께 적거나 함께 비워 주세요");
            }
            if (periodStart != null && periodEnd != null && periodStart.isAfter(periodEnd)) {
                errors.add("강좌 시작일이 끝 날짜보다 늦어요");
            }
            if (weekday != null && startTime != null && periodEnd != null) {
                int count = occurrenceCount(weekday, startTime, periodStart, periodEnd, zone, now);
                if (count > orgProperties.maxGeneratedOccurrences()) {
                    errors.add("기간 안의 회차가 " + orgProperties.maxGeneratedOccurrences()
                            + "개를 넘어요. 기간을 줄여 주세요");
                }
            }
            if (externalId != null) {
                Integer first = firstRow.putIfAbsent(externalId, row.rowNumber());
                if (first != null) {
                    errors.add("파일 안에 같은 강좌 번호가 또 있어요 (" + first + "행)");
                }
            }
            Long courseId = externalId == null ? null : courseIds.get(externalId);
            Course existing = courseId == null ? null : courses.get(courseId);
            if (existing != null && existing.archived()) {
                errors.add("보관한 강좌라 바꿀 수 없어요");
            }
            if (!errors.isEmpty()) {
                planned.add(error(row, externalId != null ? externalId : c.get(0), title != null ? title : c.get(1),
                        errors));
                continue;
            }
            int durationMinutes = duration == null ? DEFAULT_DURATION : duration;
            if (existing == null) {
                CourseRequest request = new CourseRequest(title, topic, teacherId, weekday, startTime,
                        durationMinutes, periodStart, periodEnd, null);
                String message = "새 강좌" + (studentIds.isEmpty() ? "" : ", 학생 " + studentIds.size() + "명");
                planned.add(new Planned(row.rowNumber(), externalId, title, ImportAction.CREATE, message, c, null,
                        new CourseChange(null, externalId, request, true, studentIds),
                        fingerprint("course:new|" + referenced(c, members))));
                continue;
            }
            List<String> changes = new ArrayList<>();
            diff(changes, "강좌 이름", existing.title(), title);
            diff(changes, "과목", existing.topic(), topic);
            diff(changes, "담당 선생님", existing.teacherMemberId(), teacherId);
            diff(changes, "요일", existing.weekday(), weekday);
            diff(changes, "시작 시각", existing.startTime(), startTime);
            diff(changes, "수업 시간", existing.durationMinutes(), durationMinutes);
            diff(changes, "시작일", existing.periodStart(), periodStart);
            diff(changes, "끝 날짜", existing.periodEnd(), periodEnd);
            boolean fieldsChanged = !changes.isEmpty();
            Set<Long> already = courseMembers.getOrDefault(courseId, Set.of());
            List<Long> add = studentIds.stream().filter(id -> !already.contains(id)).toList();
            if (!add.isEmpty()) {
                changes.add("학생 " + add.size() + "명 추가");
            }
            CourseRequest request = new CourseRequest(title, topic, teacherId, weekday, startTime, durationMinutes,
                    periodStart, periodEnd, existing.aiRetentionDays());
            CourseChange change = new CourseChange(courseId, externalId, request, fieldsChanged, add);
            String base = fingerprint("course:" + existing + "|members=" + new TreeSet<>(already) + "|"
                    + referenced(c, members));
            if (changes.isEmpty()) {
                planned.add(new Planned(row.rowNumber(), externalId, title, ImportAction.SKIP_UNCHANGED, null, c,
                        null, change, base));
            } else {
                planned.add(new Planned(row.rowNumber(), externalId, title, ImportAction.UPDATE,
                        clip("바뀜: " + String.join(", ", changes), MESSAGE_MAX), c, null, change, base));
            }
        }
        return planned;
    }

    /** OrgRosterService.generateOccurrences 와 같은 범위에서 만들 수 있는 회차 수 (이미 있는 회차도 센다 = 상한). */
    private int occurrenceCount(int weekday, LocalTime startTime, LocalDate periodStart, LocalDate periodEnd,
                                ZoneId zone, Instant now) {
        LocalDate from = LocalDate.ofInstant(now, zone);
        if (periodStart != null && periodStart.isAfter(from)) {
            from = periodStart;
        }
        DayOfWeek day = DayOfWeek.of(weekday);
        int count = 0;
        for (LocalDate d = from; !d.isAfter(periodEnd); d = d.plusDays(1)) {
            if (d.getDayOfWeek() == day && d.atTime(startTime).atZone(zone).toInstant().isAfter(now)) {
                count++;
                if (count > orgProperties.maxGeneratedOccurrences()) {
                    return count;
                }
                d = d.plusDays(6);
            }
        }
        return count;
    }

    // ---- 칸 해석 ----

    private static String requiredExternalId(String raw, String label, List<String> errors) {
        if (raw.isEmpty()) {
            errors.add(label + "를 적어 주세요");
            return null;
        }
        return check(() -> OrgText.externalId(raw), errors);
    }

    private static OrgRole role(String raw, List<String> errors) {
        String value = raw.strip().toUpperCase(Locale.ROOT);
        switch (value) {
            case "TEACHER", "ORG_TEACHER", "선생님", "교사" -> {
                return OrgRole.ORG_TEACHER;
            }
            case "STUDENT", "ORG_STUDENT", "학생" -> {
                return OrgRole.ORG_STUDENT;
            }
            case "ADMIN", "ORG_ADMIN", "관리자" -> {
                errors.add("파일로는 기관 관리자를 만들 수 없어요 (시스템 관리자가 지정해요)");
                return null;
            }
            default -> {
                errors.add("역할(role)은 TEACHER 또는 STUDENT 로 적어 주세요");
                return null;
            }
        }
    }

    private static Long teacher(String raw, Map<String, MemberRow> members, List<String> errors) {
        if (raw.isEmpty()) {
            return null;
        }
        MemberRow teacher = members.get(raw);
        if (teacher == null || teacher.orgRole() != OrgRole.ORG_TEACHER
                || teacher.status() == OrgMemberStatus.REMOVED) {
            errors.add(clip("담당 선생님 번호 " + raw + " 을(를) 선생님 명단에서 찾을 수 없어요 (명단을 먼저 가져와 주세요)", 200));
            return null;
        }
        return teacher.id();
    }

    private List<Long> students(String raw, Map<String, MemberRow> members, List<String> errors) {
        Set<String> ids = studentIds(raw);
        if (ids.size() > properties.maxStudentsPerCourse()) {
            errors.add("강좌 한 줄에 학생은 " + properties.maxStudentsPerCourse() + "명까지 적을 수 있어요");
            return List.of();
        }
        List<Long> found = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String id : ids) {
            MemberRow student = members.get(id);
            if (student == null || student.orgRole() != OrgRole.ORG_STUDENT
                    || student.status() == OrgMemberStatus.REMOVED) {
                missing.add(id);
            } else {
                found.add(student.id());
            }
        }
        if (!missing.isEmpty()) {
            String shown = String.join(", ", missing.subList(0, Math.min(5, missing.size())).stream()
                    .map(s -> clip(s, 64)).toList());
            errors.add("학생 명단에서 찾을 수 없는 번호: " + shown
                    + (missing.size() > 5 ? " 외 " + (missing.size() - 5) + "개" : ""));
        }
        return found;
    }

    private static Integer weekday(String raw, List<String> errors) {
        if (raw.isEmpty()) {
            return null;
        }
        String value = raw.replace("요일", "").strip();
        int index = "월화수목금토일".indexOf(value);
        if (value.length() == 1 && index >= 0) {
            return index + 1;
        }
        if (value.length() == 1 && value.charAt(0) >= '1' && value.charAt(0) <= '7') {
            return value.charAt(0) - '0';
        }
        errors.add("요일(weekday)은 1(월)~7(일) 또는 월~일로 적어 주세요");
        return null;
    }

    private static LocalTime startTime(String raw, List<String> errors) {
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return LocalTime.parse(raw, TIME);
        } catch (DateTimeParseException e) {
            errors.add("시작 시각(start_time)은 19:00 처럼 적어 주세요");
            return null;
        }
    }

    private static Integer duration(String raw, List<String> errors) {
        if (raw.isEmpty()) {
            return null;
        }
        try {
            int value = Integer.parseInt(raw);
            if (value >= 5 && value <= 600) {
                return value;
            }
        } catch (NumberFormatException e) {
            // fall through
        }
        errors.add("수업 시간(duration_minutes)은 5~600 사이 숫자(분)로 적어 주세요");
        return null;
    }

    private static LocalDate date(String raw, String column, List<String> errors) {
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.replace('/', '-').replace('.', '-'));
        } catch (DateTimeParseException e) {
            errors.add(column + " 날짜는 2026-12-01 처럼 적어 주세요");
            return null;
        }
    }

    // ---- 도움 ----

    private interface Check<T> {
        T get();
    }

    private static <T> T check(Check<T> check, List<String> errors) {
        try {
            return check.get();
        } catch (ApiException e) {
            errors.add(e.getMessage());
            return null;
        }
    }

    private static void diff(List<String> changes, String label, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changes.add(label);
        }
    }

    private static Planned error(SourceRow row, String externalId, String label, List<String> errors) {
        return new Planned(row.rowNumber(), clipOrNull(externalId, 64), clipOrNull(label, 50), ImportAction.ERROR,
                clip(String.join(" / ", errors), MESSAGE_MAX), row.cells(), null, null, null);
    }

    /** 강좌 줄이 가리키는 선생님 · 학생 명단 행 전체 (상태 · 계정 연결 포함). 하나라도 바뀌면 지문이 달라진다. */
    private static String referenced(List<String> c, Map<String, MemberRow> members) {
        StringBuilder sb = new StringBuilder("teacher=").append(members.get(c.get(3))).append("|students=");
        for (String id : studentIds(c.get(4))) {
            sb.append(members.get(id)).append(';');
        }
        return sb.toString();
    }

    /** student_external_ids 칸: ; 로 나누고 앞뒤 공백을 떼고 빈 것 · 중복은 뺀다 (순서 유지). */
    static Set<String> studentIds(String raw) {
        Set<String> ids = new LinkedHashSet<>();
        for (String part : raw.split(";", -1)) {
            String id = part.strip();
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static String memberState(MemberRow m) {
        return fingerprint("member:" + m.id() + "|" + m.displayName() + "|" + m.orgRole() + "|" + m.status());
    }

    static String fingerprint(String state) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(state.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String cellOrNull(SourceRow row, int index) {
        return index < row.cells().size() ? row.cells().get(index) : null;
    }

    private static String roleName(OrgRole role) {
        return switch (role) {
            case ORG_ADMIN -> "기관 관리자";
            case ORG_TEACHER -> "선생님";
            case ORG_STUDENT -> "학생";
        };
    }

    static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        int end = max - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }

    private static String clipOrNull(String value, int max) {
        return value == null || value.isEmpty() ? null : clip(value, max);
    }
}
