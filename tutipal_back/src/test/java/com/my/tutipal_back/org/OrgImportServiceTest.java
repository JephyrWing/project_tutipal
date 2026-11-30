package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.ClaimCode;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.Member;
import com.my.tutipal_back.org.OrgDtos.NewMember;
import com.my.tutipal_back.org.OrgDtos.Occurrence;
import com.my.tutipal_back.org.OrgImportDtos.CommitResult;
import com.my.tutipal_back.org.OrgImportDtos.ImportAction;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatch;
import com.my.tutipal_back.org.OrgImportDtos.ImportCounts;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.org.OrgImportDtos.ImportStatus;
import com.my.tutipal_back.org.OrgImportPlanner.Planned;
import com.my.tutipal_back.org.OrgImportPlanner.SourceRow;
import com.my.tutipal_back.org.OrgImportStore.BatchRow;
import com.my.tutipal_back.org.OrgImportStore.StoredRow;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OrgRow;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-136 import service: ORG_ADMIN checked before the file is read, size limit (413), the preview is stored without
 * touching the roster, commit only once / before expiry / without ERROR rows (409, nothing written), re-classification
 * at commit catches roster changes, new claim codes come back once (JSON + neutralized CSV), courses go through
 * OrgRosterService and occurrences are generated only for an active teacher.
 */
class OrgImportServiceTest {

    private static final long ORG = 1L;
    private static final long ADMIN = 10L;
    private static final long OUTSIDER = 11L;
    private static final long BATCH = 77L;
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");
    private static final String MEMBERS = "external_id,display_name,role\n";
    private static final String COURSES = "external_id,title,topic,teacher_external_id,student_external_ids,"
            + "weekday,start_time,duration_minutes,period_start,period_end\n";

    private OrgStore store;
    private OrgImportStore importStore;
    private OrgRosterService roster;
    private OrgImportService service;

    @BeforeEach
    void setUp() {
        store = mock(OrgStore.class);
        importStore = mock(OrgImportStore.class);
        roster = mock(OrgRosterService.class);
        UserService users = mock(UserService.class);
        service = new OrgImportService(roster, store, importStore, new OrgAccess(store, users), users,
                OrgImportProperties.defaults(), OrgProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));
        when(store.hasActiveRole(ADMIN, ORG, OrgRole.ORG_ADMIN)).thenReturn(true);
        when(store.org(ORG)).thenReturn(Optional.of(new OrgRow(ORG, "학원", "Asia/Seoul")));
        when(store.members(ORG, null, null)).thenReturn(List.of());
        when(store.courses(ORG)).thenReturn(List.of());
        when(importStore.courseIdsByExternalId(ORG)).thenReturn(Map.of());
        when(importStore.courseMemberIds(ORG)).thenReturn(Map.of());
        when(importStore.markCommitted(anyLong(), any(), any(), anyLong(), any(), any())).thenReturn(true);
    }

    private static MockMultipartFile csv(String body) {
        return new MockMultipartFile("file", "C:\\fakepath\\명단.csv", "text/csv",
                body.getBytes(StandardCharsets.UTF_8));
    }

    private static BatchRow batchRow(ImportKind kind, boolean committed, Instant expiresAt, int errors) {
        return new BatchRow(BATCH, ORG, kind, committed, "명단.csv", 1, new ImportCounts(1, 0, 0, errors),
                NOW.minusSeconds(60), expiresAt, committed ? NOW : null);
    }

    /**
     * Stores a preview made NOW from the current stubs: each row keeps what the admin saw (action + message) and the
     * fingerprint of the DB state it was classified against. Stubs changed after this call = "changed meanwhile".
     */
    private void storedBatch(ImportKind kind, boolean committed, Instant expiresAt, int errors, StoredRow... rows) {
        BatchRow row = batchRow(kind, committed, expiresAt, errors);
        List<SourceRow> sources = new ArrayList<>();
        for (StoredRow r : rows) {
            sources.add(new SourceRow(r.rowNumber(), OrgCsv.parseRow(r.cells()), null));
        }
        List<Planned> planned = new OrgImportPlanner(store, importStore, OrgImportProperties.defaults(),
                OrgProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC)).plan(ORG, kind, sources);
        List<StoredRow> withState = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            StoredRow r = rows[i];
            withState.add(new StoredRow(r.rowNumber(), null, null, r.action(), r.message(), r.cells(),
                    planned.get(i).baseState()));
        }
        when(importStore.lockBatch(ORG, BATCH)).thenReturn(Optional.of(row));
        when(importStore.batch(ORG, BATCH)).thenReturn(Optional.of(row));
        when(importStore.rows(BATCH)).thenReturn(withState);
    }

    /** a stored preview row: what the admin saw (action + message) and the cells to re-classify at commit. */
    private static StoredRow stored(int line, String cells, ImportAction action, String message) {
        return new StoredRow(line, null, null, action, message, cells, null);
    }

    // ---- upload ----

    @Test
    void outsiderIsRejectedBeforeTheFileIsRead() {
        MockMultipartFile file = csv(MEMBERS + "S-1,학생,STUDENT\n");
        assertThatThrownBy(() -> service.upload(OUTSIDER, ORG, ImportKind.MEMBERS, file))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> service.commit(OUTSIDER, ORG, BATCH)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.get(OUTSIDER, ORG, BATCH)).isInstanceOf(ApiException.class);
        verifyNoInteractions(importStore, roster);
    }

    @Test
    void oversizedAndEmptyFilesAreRejected() {
        OrgImportService tiny = new OrgImportService(roster, store, importStore, new OrgAccess(store,
                mock(UserService.class)), mock(UserService.class), new OrgImportProperties(
                org.springframework.util.unit.DataSize.ofBytes(10), 1000, 500, Duration.ofHours(1),
                Duration.ofMinutes(10)), OrgProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThatThrownBy(() -> tiny.upload(ADMIN, ORG, ImportKind.MEMBERS, csv(MEMBERS + "S-1,학생,STUDENT\n")))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE));
        assertThatThrownBy(() -> service.upload(ADMIN, ORG, ImportKind.MEMBERS, csv("")))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(importStore);
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadStoresAPreviewOnly() {
        when(importStore.insertBatch(eq(ORG), eq(ImportKind.MEMBERS), eq("명단.csv"), eq(2), any(), eq(ADMIN),
                eq(NOW), eq(NOW.plus(Duration.ofHours(1))))).thenReturn(BATCH);
        storedBatch(ImportKind.MEMBERS, false, NOW.plus(Duration.ofHours(1)), 1);
        ImportBatch batch = service.upload(ADMIN, ORG, ImportKind.MEMBERS,
                csv(MEMBERS + "S-1,\"=cmd\",STUDENT\nX-1,관리자,ADMIN\n"));
        assertThat(batch.status()).isEqualTo(ImportStatus.PREVIEW);
        assertThat(batch.committable()).isFalse();
        ArgumentCaptor<ImportCounts> counts = ArgumentCaptor.forClass(ImportCounts.class);
        verify(importStore).insertBatch(eq(ORG), eq(ImportKind.MEMBERS), eq("명단.csv"), eq(2), counts.capture(),
                eq(ADMIN), eq(NOW), any());
        assertThat(counts.getValue()).isEqualTo(new ImportCounts(1, 0, 0, 1));
        ArgumentCaptor<List<StoredRow>> rows = ArgumentCaptor.forClass(List.class);
        verify(importStore).insertRows(eq(BATCH), rows.capture());
        assertThat(rows.getValue()).extracting(StoredRow::cells)
                .containsExactly("S-1,=cmd,STUDENT", "X-1,관리자,ADMIN");
        verifyNoInteractions(roster);
    }

    // ---- commit guards ----

    @Test
    void commitIsRefusedWhenAlreadyCommittedExpiredOrWithErrors() {
        storedBatch(ImportKind.MEMBERS, true, NOW.plusSeconds(60), 0);
        assertConflict("이미 반영한");
        storedBatch(ImportKind.MEMBERS, false, NOW, 0);
        assertConflict("유효 시간이 지났어요");
        storedBatch(ImportKind.MEMBERS, false, NOW.plusSeconds(60), 2);
        assertConflict("오류가 있는 줄 2개");
        verifyNoInteractions(roster);
        verify(importStore, never()).markCommitted(anyLong(), any(), any(), anyLong(), any(), any());
    }

    @Test
    void otherOrgsBatchIsNotFound() {
        when(importStore.lockBatch(ORG, BATCH)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.commit(ADMIN, ORG, BATCH))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void rosterChangedAfterPreviewIs409AndWritesNothing() {
        storedBatch(ImportKind.MEMBERS, false, NOW.plusSeconds(60), 0,
                stored(2, "S-1,학생,STUDENT", ImportAction.CREATE, "학생 초대 (연결 코드 발급)"));
        // meanwhile someone added S-1 as a teacher
        when(store.members(ORG, null, null)).thenReturn(List.of(new MemberRow(5, ORG, null, OrgRole.ORG_TEACHER,
                "S-1", "선생님", OrgMemberStatus.INVITED, null, null, NOW)));
        assertConflict("미리보기 뒤에");
        verifyNoInteractions(roster);
    }

    @Test
    void aRowThatWasUnchangedInThePreviewButChangedSinceIs409() {
        // the admin saw SKIP_UNCHANGED; meanwhile someone renamed S-2, so committing would silently revert that edit
        when(store.members(ORG, null, null)).thenReturn(List.of(new MemberRow(301, ORG, null, OrgRole.ORG_STUDENT,
                "S-2", "옛 이름", OrgMemberStatus.INVITED, null, null, NOW)));
        storedBatch(ImportKind.MEMBERS, false, NOW.plusSeconds(60), 0,
                stored(2, "S-2,옛 이름,STUDENT", ImportAction.SKIP_UNCHANGED, null));
        when(store.members(ORG, null, null)).thenReturn(List.of(new MemberRow(301, ORG, null, OrgRole.ORG_STUDENT,
                "S-2", "다른 관리자가 고친 이름", OrgMemberStatus.INVITED, null, null, NOW)));
        assertConflict("미리보기와 달라짐");
        verify(importStore, never()).updateMemberName(anyLong(), any(), any());
        verify(importStore, never()).markCommitted(anyLong(), any(), any(), anyLong(), any(), any());
    }

    @Test
    void aCourseEditedByAnotherAdminAfterThePreviewIs409EvenWithTheSameSummary() {
        // preview: title A -> B (UPDATE "바뀜: 강좌 이름"); meanwhile another admin renamed A to C. Re-classifying gives the
        // same action and message, but the base state differs, so B must not overwrite C.
        when(importStore.courseIdsByExternalId(ORG)).thenReturn(Map.of("C-1", 500L));
        when(store.courses(ORG)).thenReturn(List.of(new Course(500, "A", "수학", null, null, null, null, 50, null,
                null, 30, false, 0)));
        storedBatch(ImportKind.COURSES, false, NOW.plusSeconds(60), 0,
                stored(2, "C-1,B,수학,,,,,,,", ImportAction.UPDATE, "바뀜: 강좌 이름"));
        when(store.courses(ORG)).thenReturn(List.of(new Course(500, "C", "수학", null, null, null, null, 50, null,
                null, 30, false, 0)));
        assertConflict("미리보기와 달라짐");
        verifyNoInteractions(roster);
    }

    @Test
    void aTeacherWhoLinkedTheirAccountAfterThePreviewChangesTheCourseFingerprint() {
        MemberRow invited = new MemberRow(200, ORG, null, OrgRole.ORG_TEACHER, "T-1", "선생님",
                OrgMemberStatus.INVITED, null, null, NOW);
        when(store.members(ORG, null, null)).thenReturn(List.of(invited));
        storedBatch(ImportKind.COURSES, false, NOW.plusSeconds(60), 0,
                stored(2, "C-1,수학 A,수학,T-1,,1,19:00,50,2026-12-01,2026-12-31", ImportAction.CREATE, "새 강좌"));
        when(store.members(ORG, null, null)).thenReturn(List.of(new MemberRow(200, ORG, 20L, OrgRole.ORG_TEACHER,
                "T-1", "선생님", OrgMemberStatus.ACTIVE, null, NOW, NOW)));
        assertConflict("미리보기와 달라짐");
        verifyNoInteractions(roster);
    }

    @Test
    void commitLocksTheReferencedMemberAndCourseRowsBeforeReclassifying() {
        storedBatch(ImportKind.COURSES, false, NOW.plusSeconds(60), 0,
                stored(2, "C-9,강좌,수학,,,,,,,", ImportAction.CREATE, "새 강좌"));
        // an unknown teacher / student at commit time is an ERROR -> 409, but the locks were taken first
        when(store.members(ORG, null, null)).thenReturn(List.of());
        StoredRow row = stored(2, "C-9,강좌,수학,T-1,S-2; S-1 ;S-2,,,,,", ImportAction.CREATE, "새 강좌");
        when(importStore.rows(BATCH)).thenReturn(List.of(row));
        assertConflict("미리보기 뒤에");
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(importStore, store);
        order.verify(importStore).lockMembersByExternalId(ORG, new java.util.TreeSet<>(List.of("S-1", "S-2", "T-1")));
        order.verify(importStore).lockCoursesByExternalId(ORG, new java.util.TreeSet<>(List.of("C-9")));
        order.verify(store).members(ORG, null, null);
    }

    private void assertConflict(String message) {
        assertThatThrownBy(() -> service.commit(ADMIN, ORG, BATCH))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getMessage()).contains(message);
                });
    }

    // ---- commit members ----

    @Test
    void commitInvitesUpdatesAndReturnsCodesOnce() {
        MemberRow s2 = new MemberRow(301, ORG, null, OrgRole.ORG_STUDENT, "S-2", "옛 이름", OrgMemberStatus.INVITED,
                null, null, NOW);
        MemberRow t1 = new MemberRow(200, ORG, 20L, OrgRole.ORG_TEACHER, "T-1", "선생님", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        when(store.members(ORG, null, null)).thenReturn(List.of(s2, t1));
        storedBatch(ImportKind.MEMBERS, false, NOW.plusSeconds(60), 0,
                stored(2, OrgCsv.formatRow(List.of("S-1", "=HYPERLINK(\"x\")", "STUDENT"), false),
                        ImportAction.CREATE, "학생 초대 (연결 코드 발급)"),
                stored(3, "S-2,새 이름,STUDENT", ImportAction.UPDATE, "이름: 옛 이름 → 새 이름"),
                stored(4, "T-1,선생님,TEACHER", ImportAction.SKIP_UNCHANGED, null));
        when(store.lockMember(ORG, 301)).thenReturn(Optional.of(s2));
        Instant expires = NOW.plus(Duration.ofDays(14));
        when(roster.inviteMember(ADMIN, ORG, new NewMember("=HYPERLINK(\"x\")", OrgRole.ORG_STUDENT, "S-1")))
                .thenReturn(new IssuedMember(new Member(400, "=HYPERLINK(\"x\")", "S-1", OrgRole.ORG_STUDENT,
                        OrgMemberStatus.INVITED, false, expires, null, NOW), new ClaimCode("ABCD-EFGH-JKMN", expires)));

        CommitResult result = service.commit(ADMIN, ORG, BATCH);

        assertThat(result.claimCodes()).singleElement().satisfies(c -> {
            assertThat(c.memberId()).isEqualTo(400);
            assertThat(c.claimCode()).isEqualTo("ABCD-EFGH-JKMN");
        });
        assertThat(result.claimCodesCsv()).startsWith("\uFEFFexternal_id,display_name,role,claim_code,expires_at\r\n")
                .contains("S-1,\"'=HYPERLINK(\"\"x\"\")\",STUDENT,ABCD-EFGH-JKMN," + expires + "\r\n");
        verify(importStore).updateMemberName(301, "새 이름", NOW);
        verify(store).audit(ORG, ADMIN, OrgAudit.MEMBER_UPDATED, OrgAudit.MEMBER, 301, "import batch=" + BATCH, NOW);
        ArgumentCaptor<ImportCounts> counts = ArgumentCaptor.forClass(ImportCounts.class);
        verify(importStore).markCommitted(eq(BATCH), any(), counts.capture(), eq(ADMIN), eq(NOW),
                eq(NOW.plus(Duration.ofHours(1))));
        assertThat(counts.getValue()).isEqualTo(new ImportCounts(1, 1, 1, 0));
        verify(store).audit(eq(ORG), eq(ADMIN), eq(OrgAudit.IMPORT_COMMITTED), eq(OrgAudit.ORG), eq(ORG),
                any(), eq(NOW));
    }

    @Test
    void noNewMembersMeansNoCsv() {
        when(store.members(ORG, null, null)).thenReturn(List.of(new MemberRow(301, ORG, null, OrgRole.ORG_STUDENT,
                "S-2", "옛 이름", OrgMemberStatus.INVITED, null, null, NOW)));
        storedBatch(ImportKind.MEMBERS, false, NOW.plusSeconds(60), 0,
                stored(2, "S-2,옛 이름,STUDENT", ImportAction.SKIP_UNCHANGED, null));
        CommitResult result = service.commit(ADMIN, ORG, BATCH);
        assertThat(result.claimCodes()).isEmpty();
        assertThat(result.claimCodesCsv()).isNull();
        verifyNoInteractions(roster);
    }

    @Test
    void failureInsideTheRosterServicePropagatesSoTheWholeCommitRollsBack() {
        storedBatch(ImportKind.MEMBERS, false, NOW.plusSeconds(60), 0,
                stored(2, "S-1,학생,STUDENT", ImportAction.CREATE, "학생 초대 (연결 코드 발급)"));
        doThrow(new ApiException(HttpStatus.CONFLICT, "같은 번호의 사람이 이미 명단에 있어요")).when(roster)
                .inviteMember(anyLong(), anyLong(), any());
        assertConflict("같은 번호");
        verify(importStore, never()).markCommitted(anyLong(), any(), any(), anyLong(), any(), any());
    }

    // ---- commit courses ----

    @Test
    void commitCreatesCoursesAddsStudentsAndGeneratesOnlyForAnActiveTeacher() {
        MemberRow t1 = new MemberRow(200, ORG, 20L, OrgRole.ORG_TEACHER, "T-1", "선생님", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        MemberRow t2 = new MemberRow(201, ORG, null, OrgRole.ORG_TEACHER, "T-2", "새 선생님",
                OrgMemberStatus.INVITED, null, null, NOW);
        MemberRow s1 = new MemberRow(300, ORG, null, OrgRole.ORG_STUDENT, "S-1", "학생", OrgMemberStatus.INVITED,
                null, null, NOW);
        when(store.members(ORG, null, null)).thenReturn(List.of(t1, t2, s1));
        when(store.member(ORG, 200)).thenReturn(Optional.of(t1));
        when(store.member(ORG, 201)).thenReturn(Optional.of(t2));
        when(store.accountActive(20L)).thenReturn(true);
        storedBatch(ImportKind.COURSES, false, NOW.plusSeconds(60), 0,
                stored(2, "C-1,수학 A,수학,T-1,S-1,1,19:00,50,2026-12-01,2026-12-31", ImportAction.CREATE,
                        "새 강좌, 학생 1명"),
                stored(3, "C-2,영어 B,영어,T-2,,2,18:00,,2026-12-01,2026-12-31", ImportAction.CREATE, "새 강좌"),
                stored(4, "C-3,과학,과학,,,,,,,", ImportAction.CREATE, "새 강좌"));
        when(roster.createCourse(eq(ADMIN), eq(ORG), any())).thenAnswer(inv -> {
            CourseRequest r = inv.getArgument(2);
            long id = r.title().equals("수학 A") ? 500 : r.title().equals("영어 B") ? 501 : 502;
            return new Course(id, r.title(), r.topic(), r.teacherMemberId(), null, r.weekday(), r.startTime(),
                    r.durationMinutes(), r.periodStart(), r.periodEnd(), 90, false, 0);
        });
        Occurrence occurrence = new Occurrence(900, 500, "수학 A", NOW, NOW, null, 0);
        when(roster.generateOccurrences(eq(ADMIN), eq(ORG), eq(500L), any()))
                .thenReturn(List.of(occurrence, occurrence));

        CommitResult result = service.commit(ADMIN, ORG, BATCH);

        verify(importStore).setCourseExternalId(500, "C-1");
        verify(importStore).setCourseExternalId(501, "C-2");
        verify(importStore).setCourseExternalId(502, "C-3");
        verify(roster).addCourseMember(ADMIN, ORG, 500, 300);
        verify(roster, never()).generateOccurrences(eq(ADMIN), eq(ORG), eq(501L), any());
        verify(roster, never()).generateOccurrences(eq(ADMIN), eq(ORG), eq(502L), any());
        assertThat(result.courses()).extracting(c -> c.courseId() + ":" + c.studentsAdded() + ":"
                + c.occurrencesCreated()).containsExactly("500:1:2", "501:0:0", "502:0:0");
        assertThat(result.courses().get(0).note()).isNull();
        assertThat(result.courses().get(1).note()).contains("계정을 연결한 뒤");
        assertThat(result.courses().get(2).note()).contains("요일");
        assertThat(result.claimCodesCsv()).isNull();
    }

    @Test
    void unchangedCourseIsNotRewrittenButMissingOccurrencesAreStillGenerated() {
        MemberRow t1 = new MemberRow(200, ORG, 20L, OrgRole.ORG_TEACHER, "T-1", "선생님", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        when(store.members(ORG, null, null)).thenReturn(List.of(t1));
        when(store.member(ORG, 200)).thenReturn(Optional.of(t1));
        when(store.accountActive(20L)).thenReturn(true);
        when(store.courses(ORG)).thenReturn(List.of(new Course(500, "수학 A", "수학", 200L, "선생님", 1,
                java.time.LocalTime.of(19, 0), 50, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), 30, false,
                0)));
        when(importStore.courseIdsByExternalId(ORG)).thenReturn(Map.of("C-1", 500L));
        storedBatch(ImportKind.COURSES, false, NOW.plusSeconds(60), 0,
                stored(2, "C-1,수학 A,수학,T-1,,1,19:00,50,2026-12-01,2026-12-31", ImportAction.SKIP_UNCHANGED,
                        null));
        when(roster.generateOccurrences(anyLong(), anyLong(), anyLong(), any())).thenReturn(List.of());

        CommitResult result = service.commit(ADMIN, ORG, BATCH);

        assertThat(result.courses()).singleElement().satisfies(c -> {
            assertThat(c.action()).isEqualTo(ImportAction.SKIP_UNCHANGED);
            assertThat(c.courseId()).isEqualTo(500);
        });
        verify(roster, never()).updateCourse(anyLong(), anyLong(), anyLong(), any());
        verify(roster, never()).createCourse(anyLong(), anyLong(), any());
        verify(roster, never()).addCourseMember(anyLong(), anyLong(), anyLong(), anyLong());
        verify(roster).generateOccurrences(eq(ADMIN), eq(ORG), eq(500L), any());
        verify(importStore, never()).setCourseExternalId(anyLong(), any());
    }

    @Test
    void templateHasBomAndHeader() {
        assertThat(service.template(ADMIN, ORG, ImportKind.MEMBERS))
                .isEqualTo("\uFEFFexternal_id,display_name,role\r\n");
        assertThatThrownBy(() -> service.template(OUTSIDER, ORG, ImportKind.COURSES)).isInstanceOf(ApiException.class);
    }
}
