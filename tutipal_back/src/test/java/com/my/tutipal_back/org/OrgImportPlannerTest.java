package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgImportDtos.ImportAction;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.org.OrgImportPlanner.Planned;
import com.my.tutipal_back.org.OrgImportPlanner.SourceRow;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OrgRow;

/**
 * PT-136 file reading (header validation, limits, blank lines, column counts) and the per-row classification against
 * the current roster: CREATE / UPDATE / SKIP_UNCHANGED / ERROR with Korean messages; CSV can never create ORG_ADMIN or
 * change a role.
 */
class OrgImportPlannerTest {

    private static final long ORG = 1L;
    /** Monday 2026-11-30 09:00 KST */
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    private OrgStore store;
    private OrgImportStore importStore;
    private OrgImportPlanner planner;

    @BeforeEach
    void setUp() {
        store = mock(OrgStore.class);
        importStore = mock(OrgImportStore.class);
        planner = new OrgImportPlanner(store, importStore, OrgImportProperties.defaults(), OrgProperties.defaults(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        when(store.org(ORG)).thenReturn(Optional.of(new OrgRow(ORG, "학원", "Asia/Seoul")));
        when(store.members(ORG, null, null)).thenReturn(List.of(
                member(200, "T-1", "김선생", OrgRole.ORG_TEACHER, OrgMemberStatus.ACTIVE),
                member(300, "S-1", "학생일", OrgRole.ORG_STUDENT, OrgMemberStatus.INVITED),
                member(301, "S-2", "학생이", OrgRole.ORG_STUDENT, OrgMemberStatus.ACTIVE),
                member(302, "S-9", "빠진학생", OrgRole.ORG_STUDENT, OrgMemberStatus.REMOVED),
                member(100, "A-1", "관리자", OrgRole.ORG_ADMIN, OrgMemberStatus.ACTIVE)));
        when(store.courses(ORG)).thenReturn(List.of(
                course(500, "수학 A", 200L, 1, LocalTime.of(19, 0), false),
                course(501, "옛 강좌", null, null, null, true)));
        when(importStore.courseIdsByExternalId(ORG)).thenReturn(Map.of("C-1", 500L, "C-OLD", 501L));
        when(importStore.courseMemberIds(ORG)).thenReturn(Map.of(500L, Set.of(300L)));
    }

    private static MemberRow member(long id, String ext, String name, OrgRole role, OrgMemberStatus status) {
        return new MemberRow(id, ORG, status == OrgMemberStatus.INVITED ? null : id + 1000, role, ext, name, status,
                null, null, NOW);
    }

    private static Course course(long id, String title, Long teacher, Integer weekday, LocalTime start,
                                 boolean archived) {
        return new Course(id, title, "수학", teacher, null, weekday, start, 50, LocalDate.of(2026, 12, 1),
                LocalDate.of(2027, 2, 28), 30, archived, 1);
    }

    private static List<SourceRow> read(ImportKind kind, String csv) {
        return OrgImportPlanner.read(kind, csv.getBytes(StandardCharsets.UTF_8), 1000);
    }

    private static ApiException readError(ImportKind kind, String csv, int maxRows) {
        try {
            OrgImportPlanner.read(kind, csv.getBytes(StandardCharsets.UTF_8), maxRows);
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("expected ApiException");
    }

    // ---- reading ----

    @Test
    void headerMayBeReorderedPaddedAndCaseInsensitiveAndCellsAreTrimmed() {
        List<SourceRow> rows = read(ImportKind.MEMBERS, "\uFEFF Role ,EXTERNAL_ID,display_name\n student , S-5 , 새 학생 \n");
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.rowNumber()).isEqualTo(2);
            assertThat(r.cells()).containsExactly("S-5", "새 학생", "student");
            assertThat(r.structuralError()).isNull();
        });
    }

    @Test
    void headerProblemsAre400WithTheColumnNames() {
        ApiException missing = readError(ImportKind.MEMBERS, "external_id,display_name\nS-1,a\n", 10);
        assertThat(missing.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missing.getMessage()).contains("없는 열: role");
        assertThat(readError(ImportKind.MEMBERS, "external_id,display_name,role,email\n", 10).getMessage())
                .contains("모르는 열: email");
        assertThat(readError(ImportKind.MEMBERS, "external_id,display_name,role,role\n", 10).getMessage())
                .contains("두 번 나온 열: role");
        assertThat(readError(ImportKind.MEMBERS, "\n\n", 10).getMessage()).contains("빈 파일");
        assertThat(readError(ImportKind.MEMBERS, "external_id,display_name,role\n,,\n", 10).getMessage())
                .contains("가져올 줄이 없어요");
        assertThat(readError(ImportKind.MEMBERS, "a,\"b", 10).getMessage()).contains("따옴표");
    }

    @Test
    void rowLimitCountsOnlyNonBlankRows() {
        String header = "external_id,display_name,role\n";
        assertThat(OrgImportPlanner.read(ImportKind.MEMBERS,
                (header + "S-1,a,STUDENT\n\n,,\nS-2,b,STUDENT\n").getBytes(StandardCharsets.UTF_8), 2)).hasSize(2);
        assertThat(readError(ImportKind.MEMBERS, header + "S-1,a,STUDENT\nS-2,b,STUDENT\nS-3,c,STUDENT\n", 2)
                .getMessage()).contains("2줄까지");
        // a row hidden behind thousands of blank lines is still seen (and counted)
        assertThat(readError(ImportKind.MEMBERS, header + "S-1,a,STUDENT\n" + "\n".repeat(10_000)
                + "S-2,b,STUDENT\nS-3,c,STUDENT\n", 2).getMessage()).contains("2줄까지");
        assertThat(OrgImportPlanner.read(ImportKind.MEMBERS, (header + "S-1,a,STUDENT\n" + "\n".repeat(10_000)
                + "S-2,b,STUDENT\n").getBytes(StandardCharsets.UTF_8), 2)).extracting(SourceRow::rowNumber)
                .containsExactly(2, 10_003);
    }

    @Test
    void wrongCellCountIsARowErrorButTrailingBlankCellsAreFine() {
        List<SourceRow> rows = read(ImportKind.MEMBERS,
                "external_id,display_name,role\nS-1,a,STUDENT,,\nS-2,b\nS-3,c,STUDENT,extra\n");
        assertThat(rows.get(0).structuralError()).isNull();
        assertThat(rows.get(1).structuralError()).contains("칸 개수");
        assertThat(rows.get(2).structuralError()).contains("칸 개수");
    }

    // ---- members ----

    @Test
    void membersAreClassifiedAgainstTheRoster() {
        List<Planned> plan = planner.plan(ORG, ImportKind.MEMBERS, read(ImportKind.MEMBERS, """
                external_id,display_name,role
                S-5,새 학생,STUDENT
                S-1,학생일,student
                S-2,이름 바뀜,STUDENT
                T-1,김선생,TEACHER
                T-2,새 선생,선생님
                """));
        assertThat(plan).extracting(Planned::action).containsExactly(ImportAction.CREATE,
                ImportAction.SKIP_UNCHANGED, ImportAction.UPDATE, ImportAction.SKIP_UNCHANGED, ImportAction.CREATE);
        assertThat(plan.get(0).member().invite().orgRole()).isEqualTo(OrgRole.ORG_STUDENT);
        assertThat(plan.get(2).member().memberId()).isEqualTo(301L);
        assertThat(plan.get(2).message()).isEqualTo("이름: 학생이 → 이름 바뀜");
        assertThat(plan.get(4).member().invite().orgRole()).isEqualTo(OrgRole.ORG_TEACHER);
    }

    @Test
    void memberErrorsNeverEscalateOrReuseNumbers() {
        List<Planned> plan = planner.plan(ORG, ImportKind.MEMBERS, read(ImportKind.MEMBERS, """
                external_id,display_name,role
                X-1,관리자 시도,ADMIN
                X-2,관리자 시도,ORG_ADMIN
                S-1,학생일,TEACHER
                A-1,관리자,STUDENT
                S-9,빠진학생,STUDENT
                ,번호 없음,STUDENT
                N-1,,STUDENT
                N-2,역할 없음,
                D-1,하나,STUDENT
                D-1,둘,STUDENT
                """));
        // only the second D-1 is the duplicate (the first is a valid row; the batch still cannot be committed)
        assertThat(plan.subList(0, 8)).extracting(Planned::action).containsOnly(ImportAction.ERROR);
        assertThat(plan.get(8).action()).isEqualTo(ImportAction.CREATE);
        assertThat(plan.get(9).action()).isEqualTo(ImportAction.ERROR);
        assertThat(plan.get(0).message()).contains("기관 관리자를 만들 수 없어요");
        assertThat(plan.get(1).message()).contains("기관 관리자를 만들 수 없어요");
        assertThat(plan.get(2).message()).contains("이미 학생(으)로 명단에 있어요");
        assertThat(plan.get(3).message()).contains("이미 기관 관리자(으)로");
        assertThat(plan.get(4).message()).contains("명단에서 뺀 사람의 번호");
        assertThat(plan.get(5).message()).contains("번호(external_id)를 적어 주세요");
        assertThat(plan.get(6).message()).contains("이름은");
        assertThat(plan.get(7).message()).contains("TEACHER 또는 STUDENT");
        assertThat(plan.get(9).message()).contains("파일 안에 같은 번호가 또 있어요 (10행)");
        assertThat(plan.subList(0, 8)).allSatisfy(p -> {
            assertThat(p.member()).isNull();
            assertThat(p.course()).isNull();
        });
    }

    // ---- courses ----

    private static final String COURSE_HEADER = "external_id,title,topic,teacher_external_id,student_external_ids,"
            + "weekday,start_time,duration_minutes,period_start,period_end\n";

    @Test
    void newCourseWithStudentsAndExistingCourseUnchangedOrUpdated() {
        List<Planned> plan = planner.plan(ORG, ImportKind.COURSES, read(ImportKind.COURSES, COURSE_HEADER
                + "C-2,영어 B,영어,T-1,S-1; S-2 ;S-1,수,18:30,60,2026-12-01,2027-01-31\n"
                + "C-1,수학 A,수학,T-1,S-1,1,19:00,50,2026-12-01,2027-02-28\n"
                + "C-1x,수학 A,수학,T-1,,월,19:00,,2026/12/01,2027.02.28\n"));
        assertThat(plan.get(0).action()).isEqualTo(ImportAction.CREATE);
        assertThat(plan.get(0).course().courseId()).isNull();
        assertThat(plan.get(0).course().addStudents()).containsExactly(300L, 301L);
        assertThat(plan.get(0).course().request().weekday()).isEqualTo(3);
        assertThat(plan.get(0).course().request().aiRetentionDays()).isNull();
        assertThat(plan.get(1).action()).isEqualTo(ImportAction.SKIP_UNCHANGED);
        // a different code = a new course (no title matching); Korean weekday and / . dates are accepted
        assertThat(plan.get(2).action()).isEqualTo(ImportAction.CREATE);
        assertThat(plan.get(2).course().request().weekday()).isEqualTo(1);
        assertThat(plan.get(2).course().request().durationMinutes()).isEqualTo(50);
    }

    @Test
    void courseUpdateListsTheChangesAndKeepsRetention() {
        List<Planned> plan = planner.plan(ORG, ImportKind.COURSES, read(ImportKind.COURSES, COURSE_HEADER
                + "C-1,수학 A 심화,수학,,S-1;S-2,,,90,2026-12-01,2027-02-28\n"));
        Planned p = plan.getFirst();
        assertThat(p.action()).isEqualTo(ImportAction.UPDATE);
        assertThat(p.message()).isEqualTo("바뀜: 강좌 이름, 담당 선생님, 요일, 시작 시각, 수업 시간, 학생 1명 추가");
        assertThat(p.course().courseId()).isEqualTo(500L);
        assertThat(p.course().fieldsChanged()).isTrue();
        assertThat(p.course().addStudents()).containsExactly(301L);
        assertThat(p.course().request().aiRetentionDays()).isEqualTo(30);
        assertThat(p.course().request().teacherMemberId()).isNull();
    }

    @Test
    void studentsOnlyChangeIsAnUpdateWithoutCourseFieldChanges() {
        Planned p = planner.plan(ORG, ImportKind.COURSES, read(ImportKind.COURSES, COURSE_HEADER
                + "C-1,수학 A,수학,T-1,S-2,1,19:00,50,2026-12-01,2027-02-28\n")).getFirst();
        assertThat(p.action()).isEqualTo(ImportAction.UPDATE);
        assertThat(p.course().fieldsChanged()).isFalse();
        assertThat(p.message()).isEqualTo("바뀜: 학생 1명 추가");
    }

    @Test
    void courseErrors() {
        List<Planned> plan = planner.plan(ORG, ImportKind.COURSES, read(ImportKind.COURSES, COURSE_HEADER
                + "E-1,강좌,수학,S-1,,,,,,\n"
                + "E-2,강좌,수학,,T-1;S-9;NOPE,,,,,\n"
                + "E-3,강좌,수학,,,1,,,,\n"
                + "E-4,강좌,수학,,,8,25:00,3,2026-13-01,\n"
                + "E-5,강좌,수학,,,,,,2027-01-02,2027-01-01\n"
                + "E-6,강좌,수학,,,1,19:00,,,2035-01-01\n"
                + "C-OLD,옛 강좌,수학,,,,,,,\n"
                + ",강좌,,,,,,,,\n"
                + "E-1,중복,수학,,,,,,,\n"));
        assertThat(plan).extracting(Planned::action).containsOnly(ImportAction.ERROR);
        assertThat(plan.get(0).message()).contains("담당 선생님 번호 S-1");
        assertThat(plan.get(1).message()).contains("학생 명단에서 찾을 수 없는 번호: T-1, S-9, NOPE");
        assertThat(plan.get(2).message()).contains("함께 적거나 함께 비워");
        assertThat(plan.get(3).message()).contains("요일(weekday)").contains("시작 시각(start_time)")
                .contains("duration_minutes").contains("period_start");
        assertThat(plan.get(4).message()).contains("시작일이 끝 날짜보다 늦어요");
        assertThat(plan.get(5).message()).contains("200개를 넘어요");
        assertThat(plan.get(6).message()).contains("보관한 강좌");
        assertThat(plan.get(7).message()).contains("강좌 번호(external_id)").contains("과목 이름");
        assertThat(plan.get(8).message()).contains("같은 강좌 번호가 또 있어요 (2행)");
    }

    @Test
    void tooManyStudentsInOneCourseRow() {
        OrgImportPlanner small = new OrgImportPlanner(store, importStore,
                new OrgImportProperties(OrgImportProperties.defaults().maxFileSize(), 1000, 1,
                        OrgImportProperties.defaults().batchTtl(), OrgImportProperties.defaults().cleanupInterval()),
                OrgProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));
        Planned p = small.plan(ORG, ImportKind.COURSES, read(ImportKind.COURSES, COURSE_HEADER
                + "C-9,강좌,수학,,S-1;S-2,,,,,\n")).getFirst();
        assertThat(p.action()).isEqualTo(ImportAction.ERROR);
        assertThat(p.message()).contains("1명까지");
    }

    @Test
    void readRejectsNonUtf8() {
        assertThatThrownBy(() -> OrgImportPlanner.read(ImportKind.MEMBERS,
                "external_id,display_name,role\nS-1,학생,STUDENT\n".getBytes(java.nio.charset.Charset.forName("MS949")),
                10)).isInstanceOf(ApiException.class).hasMessageContaining("UTF-8");
    }
}
