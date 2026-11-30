package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.GenerateRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.NewMember;
import com.my.tutipal_back.org.OrgDtos.Occurrence;
import com.my.tutipal_back.org.OrgDtos.OccurrenceRequest;
import com.my.tutipal_back.org.OrgDtos.OrgAlert;
import com.my.tutipal_back.org.OrgDtos.OrgAlertType;
import com.my.tutipal_back.org.OrgStore.CourseFields;
import com.my.tutipal_back.org.OrgStore.CourseRef;
import com.my.tutipal_back.org.OrgStore.CourseRow;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OrgRow;
import com.my.tutipal_back.org.OrgStore.SessionRef;
import com.my.tutipal_back.org.OrgStore.TeacherMissingRow;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.sessions.service.StudySessionService.ScheduledRoom;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 org admin service: OrgAccess gates every call (other org → 403, nothing written), roster ids are scoped by
 * org (404), claim codes are stored only as hashes, occurrences pre-create rooms with the course teacher as owner and
 * the linked course students, and a course that loses its teacher keeps its unopened rooms in a grace period
 * (PT-146, PM 2026-11-30) instead of cancelling them (an org admin never owns a room).
 */
class OrgRosterServiceTest {

    private static final long ORG = 1L;
    private static final long OTHER_ORG = 2L;
    private static final long ADMIN = 10L;
    private static final long TEACHER_USER = 20L;
    private static final long STUDENT_USER = 30L;
    private static final long TEACHER_MEMBER = 200L;
    private static final long STUDENT_MEMBER = 300L;
    private static final long COURSE = 500L;
    /** Monday 2026-11-30 09:00 KST */
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    private OrgStore store;
    private StudySessionService sessions;
    private UserService users;
    private OrgRosterService service;

    @BeforeEach
    void setUp() {
        store = mock(OrgStore.class);
        sessions = mock(StudySessionService.class);
        users = mock(UserService.class);
        OrgAccess access = new OrgAccess(store, users);
        service = new OrgRosterService(store, access, new OrgRooms(store, sessions),
                new OrgTeacherGrace(store, sessions, OrgProperties.defaults()), sessions, users,
                OrgProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));
        when(store.hasActiveRole(ADMIN, ORG, OrgRole.ORG_ADMIN)).thenReturn(true);
        when(store.org(ORG)).thenReturn(Optional.of(new OrgRow(ORG, "학원", "Asia/Seoul")));
        when(store.member(ORG, TEACHER_MEMBER)).thenReturn(Optional.of(teacher(OrgMemberStatus.ACTIVE)));
        when(store.lockMember(ORG, TEACHER_MEMBER)).thenReturn(Optional.of(teacher(OrgMemberStatus.ACTIVE)));
        when(store.lockMember(ORG, STUDENT_MEMBER)).thenReturn(Optional.of(student(OrgMemberStatus.ACTIVE)));
        when(store.lockCourse(ORG, COURSE)).thenReturn(Optional.of(course(false, TEACHER_MEMBER)));
        when(store.activeStudentUserIds(COURSE)).thenReturn(List.of(STUDENT_USER));
        when(store.accountActive(TEACHER_USER)).thenReturn(true);
        when(store.course(anyLong(), anyLong()))
                .thenAnswer(i -> store.lockCourse(i.getArgument(0), i.getArgument(1)));
    }

    private static MemberRow teacher(OrgMemberStatus status) {
        return new MemberRow(TEACHER_MEMBER, ORG, status == OrgMemberStatus.INVITED ? null : TEACHER_USER,
                OrgRole.ORG_TEACHER, "T-1", "선생님", status, null, null, NOW);
    }

    private static MemberRow student(OrgMemberStatus status) {
        return new MemberRow(STUDENT_MEMBER, ORG, status == OrgMemberStatus.INVITED ? null : STUDENT_USER,
                OrgRole.ORG_STUDENT, "S-1", "학생", status, null, null, NOW);
    }

    private static CourseRow course(boolean archived, Long teacherMember) {
        return new CourseRow(COURSE, ORG, new CourseFields("수학 A", "수학", teacherMember, 1, LocalTime.of(19, 0), 50,
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 14), 30), archived);
    }

    // ---- access ----

    @Test
    void actorWhoIsNotAdminOfThatOrgGetsForbiddenEverywhereAndNothingIsWritten() {
        long outsider = 99L;
        List<ThrowingCallable> calls = List.of(
                () -> service.members(outsider, ORG, null, null),
                () -> service.inviteMember(outsider, ORG, new NewMember("학생", OrgRole.ORG_STUDENT, null)),
                () -> service.reissueClaimCode(outsider, ORG, STUDENT_MEMBER),
                () -> service.removeMember(outsider, ORG, STUDENT_MEMBER),
                () -> service.courses(outsider, ORG),
                () -> service.createCourse(outsider, ORG, courseRequest(null)),
                () -> service.updateCourse(outsider, ORG, COURSE, courseRequest(null)),
                () -> service.archiveCourse(outsider, ORG, COURSE),
                () -> service.courseMembers(outsider, ORG, COURSE),
                () -> service.addCourseMember(outsider, ORG, COURSE, STUDENT_MEMBER),
                () -> service.removeCourseMember(outsider, ORG, COURSE, STUDENT_MEMBER),
                () -> service.occurrences(outsider, ORG, COURSE),
                () -> service.createOccurrence(outsider, ORG, COURSE, new OccurrenceRequest(NOW.plusSeconds(3600), null)),
                () -> service.generateOccurrences(outsider, ORG, COURSE, null),
                () -> service.cancelOccurrence(outsider, ORG, COURSE, 1L),
                () -> service.audit(outsider, ORG, null),
                () -> service.alerts(outsider, ORG),
                () -> service.alerts(ADMIN, OTHER_ORG),
                () -> service.findMemberByExternalId(outsider, ORG, "S-1"),
                // an admin of org 1 is an outsider of org 2
                () -> service.members(ADMIN, OTHER_ORG, null, null),
                () -> service.removeMember(ADMIN, OTHER_ORG, STUDENT_MEMBER));
        for (ThrowingCallable call : calls) {
            assertStatus(call, HttpStatus.FORBIDDEN);
        }
        verify(store, never()).insertMember(anyLong(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(store, never()).remove(anyLong(), any());
        verify(store, never()).audit(anyLong(), any(), any(), any(), anyLong(), any(), any());
        verify(sessions, never()).createScheduled(any());
    }

    @Test
    void memberOfAnotherOrgIsNotFoundInsideMyOrg() {
        when(store.lockMember(ORG, 777L)).thenReturn(Optional.empty());

        assertStatus(() -> service.removeMember(ADMIN, ORG, 777L), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.reissueClaimCode(ADMIN, ORG, 777L), HttpStatus.NOT_FOUND);
        verify(store, never()).remove(anyLong(), any());
    }

    // ---- roster ----

    @Test
    void inviteStoresOnlyTheHashOfAOneTimeCodeAndAudits() {
        when(store.member(eq(ORG), anyLong())).thenReturn(Optional.of(student(OrgMemberStatus.INVITED)));
        when(store.insertMember(anyLong(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(STUDENT_MEMBER);

        IssuedMember issued = service.inviteMember(ADMIN, ORG, new NewMember("  학생  ", OrgRole.ORG_STUDENT, " S-1 "));

        String code = issued.claimCode().code();
        assertThat(code).matches("[A-HJKMNP-Z2-9]{4}-[A-HJKMNP-Z2-9]{4}-[A-HJKMNP-Z2-9]{4}");
        assertThat(issued.claimCode().expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(14)));
        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        verify(store).insertMember(eq(ORG), isNull(), eq(OrgRole.ORG_STUDENT), eq("S-1"), eq("학생"),
                eq(OrgMemberStatus.INVITED), hash.capture(), eq(NOW.plus(Duration.ofDays(14))), eq(NOW));
        assertThat(hash.getValue()).hasSize(64).isEqualTo(ClaimCodes.hash(ClaimCodes.normalize(code)))
                .doesNotContain(code.replace("-", ""));
        verify(store).audit(ORG, ADMIN, OrgAudit.MEMBER_INVITED, OrgAudit.MEMBER, STUDENT_MEMBER, "role=ORG_STUDENT",
                NOW);
    }

    @Test
    void orgAdminCannotInviteOrManageOrgAdmins() {
        assertStatus(() -> service.inviteMember(ADMIN, ORG, new NewMember("관리자", OrgRole.ORG_ADMIN, null)),
                HttpStatus.FORBIDDEN);
        when(store.lockMember(ORG, 1L)).thenReturn(Optional.of(new MemberRow(1L, ORG, ADMIN, OrgRole.ORG_ADMIN, null,
                "관리자", OrgMemberStatus.ACTIVE, null, null, NOW)));
        assertStatus(() -> service.removeMember(ADMIN, ORG, 1L), HttpStatus.FORBIDDEN);
        verify(store, never()).remove(anyLong(), any());
    }

    @Test
    void duplicateExternalIdIsAConflict() {
        when(store.externalIdTaken(ORG, "S-1")).thenReturn(true);

        assertStatus(() -> service.inviteMember(ADMIN, ORG, new NewMember("학생", OrgRole.ORG_STUDENT, "S-1")),
                HttpStatus.CONFLICT);
    }

    @Test
    void reissueReplacesTheHashOnlyForInvitedPeople() {
        when(store.lockMember(ORG, STUDENT_MEMBER)).thenReturn(Optional.of(student(OrgMemberStatus.INVITED)));

        var code = service.reissueClaimCode(ADMIN, ORG, STUDENT_MEMBER);

        verify(store).setClaim(STUDENT_MEMBER, ClaimCodes.hash(ClaimCodes.normalize(code.code())),
                NOW.plus(Duration.ofDays(14)), NOW);
        when(store.lockMember(ORG, STUDENT_MEMBER)).thenReturn(Optional.of(student(OrgMemberStatus.ACTIVE)));
        assertStatus(() -> service.reissueClaimCode(ADMIN, ORG, STUDENT_MEMBER), HttpStatus.CONFLICT);
    }

    @Test
    void removedTeacherStartsTheGraceKeepsUnopenedRoomsNeverMakesTheAdminOwnerAndClearsTheCourse() {
        when(store.coursesTaughtBy(TEACHER_MEMBER)).thenReturn(List.of(COURSE));
        when(store.markTeacherMissing(List.of(COURSE), NOW)).thenReturn(List.of(new CourseRef(COURSE, ORG)));
        when(store.teacherlessScheduledSessions(List.of(COURSE))).thenReturn(List.of(41L, 42L));

        service.removeMember(ADMIN, ORG, TEACHER_MEMBER);

        InOrder order = inOrder(store, sessions);
        order.verify(store).lockCourses(List.of(COURSE));
        order.verify(store).clearTeacher(TEACHER_MEMBER, NOW);
        order.verify(store).markTeacherMissing(List.of(COURSE), NOW);
        order.verify(sessions).detachScheduledOwner(41L);
        order.verify(sessions).detachScheduledOwner(42L);
        verify(store).audit(eq(ORG), eq(ADMIN), eq(OrgAudit.COURSE_TEACHER_MISSING), eq(OrgAudit.COURSE), eq(COURSE),
                anyString(), eq(NOW));
        // PT-146: nothing is cancelled now; PM 2026-11-30: an org admin never becomes a room owner
        verify(sessions, never()).cancelIfScheduled(any());
        verify(sessions, never()).cancelScheduled(any());
        verify(sessions, never()).transferOrgOwner(any(), any());
        verify(store, never()).liveSessionsOfCourses(any());
        verify(store).remove(TEACHER_MEMBER, NOW);
        verify(store).audit(ORG, ADMIN, OrgAudit.MEMBER_REMOVED, OrgAudit.MEMBER, TEACHER_MEMBER, "role=ORG_TEACHER",
                NOW);
    }

    @Test
    void removedStudentLeavesOnlyRoomsThatHaveNotOpened() {
        when(store.coursesOfMember(STUDENT_MEMBER)).thenReturn(List.of(COURSE));
        when(store.liveSessionsOfCourses(List.of(COURSE))).thenReturn(List.of(41L, 42L));

        service.removeMember(ADMIN, ORG, STUDENT_MEMBER);

        verify(sessions).removeScheduledStudent(41L, STUDENT_USER);
        verify(sessions).removeScheduledStudent(42L, STUDENT_USER);
        verify(store).remove(STUDENT_MEMBER, NOW);
    }

    @Test
    void removingAnAlreadyRemovedMemberChangesNothing() {
        when(store.lockMember(ORG, STUDENT_MEMBER)).thenReturn(Optional.of(student(OrgMemberStatus.REMOVED)));

        service.removeMember(ADMIN, ORG, STUDENT_MEMBER);

        verify(store, never()).remove(anyLong(), any());
        verify(store, never()).audit(anyLong(), any(), any(), any(), anyLong(), any(), any());
    }

    // ---- courses ----

    @Test
    void courseNeedsWeekdayAndStartTimeTogetherAndATeacherFromTheRoster() {
        assertStatus(() -> service.createCourse(ADMIN, ORG, new CourseRequest("수학", "수학", null, 1, null, null, null,
                null, null)), HttpStatus.BAD_REQUEST);
        when(store.lockMember(ORG, 999L)).thenReturn(Optional.empty());
        assertStatus(() -> service.createCourse(ADMIN, ORG, courseRequest(999L)), HttpStatus.BAD_REQUEST);
        assertStatus(() -> service.createCourse(ADMIN, ORG, courseRequest(STUDENT_MEMBER)), HttpStatus.BAD_REQUEST);
        // a teacher removed by a concurrent request is seen under the row lock and refused
        when(store.lockMember(ORG, TEACHER_MEMBER)).thenReturn(Optional.of(teacher(OrgMemberStatus.REMOVED)));
        assertStatus(() -> service.updateCourse(ADMIN, ORG, COURSE, courseRequest(TEACHER_MEMBER)),
                HttpStatus.BAD_REQUEST);
        verify(store, never()).updateCourse(anyLong(), any(), any());
        verify(store, never()).insertCourse(anyLong(), any(), any());
    }

    @Test
    void addingALinkedStudentToACourseAlsoAddsThemToItsLiveRooms() {
        when(store.addCourseMember(COURSE, STUDENT_MEMBER, NOW)).thenReturn(true);
        when(store.liveSessionsOfCourses(List.of(COURSE))).thenReturn(List.of(41L));

        service.addCourseMember(ADMIN, ORG, COURSE, STUDENT_MEMBER);

        verify(sessions).addOrgStudent(41L, STUDENT_USER);
    }

    @Test
    void onlyRosterStudentsCanJoinACourse() {
        assertStatus(() -> service.addCourseMember(ADMIN, ORG, COURSE, TEACHER_MEMBER), HttpStatus.BAD_REQUEST);
        verify(store, never()).addCourseMember(anyLong(), anyLong(), any());
    }

    @Test
    void changingTheCourseTeacherMovesLiveRoomsToTheNewTeacher() {
        long newTeacherMember = 201L;
        MemberRow newTeacher = new MemberRow(newTeacherMember, ORG, 21L, OrgRole.ORG_TEACHER, null, "새 선생님",
                OrgMemberStatus.ACTIVE, null, null, NOW);
        when(store.member(ORG, newTeacherMember)).thenReturn(Optional.of(newTeacher));
        when(store.lockMember(ORG, newTeacherMember)).thenReturn(Optional.of(newTeacher));
        when(store.liveSessionsOfCourses(List.of(COURSE))).thenReturn(List.of(41L));
        when(sessions.transferOrgOwner(41L, 21L)).thenReturn(true);
        when(store.courses(ORG)).thenReturn(List.of(new OrgDtos.Course(COURSE, "수학 A", "수학", newTeacherMember,
                "새 선생님", 1, LocalTime.of(19, 0), 50, null, null, 30, false, 0)));

        service.updateCourse(ADMIN, ORG, COURSE, courseRequest(newTeacherMember));

        verify(sessions).transferOrgOwner(41L, 21L);
        verify(sessions, never()).cancelIfScheduled(any());
        verify(store).clearTeacherMissing(List.of(COURSE), NOW);
        verify(store, never()).markTeacherMissing(any(), any());
    }

    @Test
    void assigningALinkedTeacherDuringTheGraceEndsItAndMovesTheWaitingRooms() {
        when(store.lockCourse(ORG, COURSE)).thenReturn(Optional.of(course(false, null)));
        when(store.liveSessionsOfCourses(List.of(COURSE))).thenReturn(List.of(41L, 42L));
        when(sessions.transferOrgOwner(41L, TEACHER_USER)).thenReturn(true);
        when(sessions.transferOrgOwner(42L, TEACHER_USER)).thenReturn(true);
        when(store.clearTeacherMissing(List.of(COURSE), NOW)).thenReturn(List.of(new CourseRef(COURSE, ORG)));
        when(store.courses(ORG)).thenReturn(List.of(new OrgDtos.Course(COURSE, "수학 A", "수학", TEACHER_MEMBER,
                "선생님", 1, LocalTime.of(19, 0), 50, null, null, 30, false, 0)));

        service.updateCourse(ADMIN, ORG, COURSE, courseRequest(TEACHER_MEMBER));

        verify(sessions).transferOrgOwner(41L, TEACHER_USER);
        verify(sessions).transferOrgOwner(42L, TEACHER_USER);
        verify(store, times(2)).audit(eq(ORG), eq(ADMIN), eq(OrgAudit.SESSION_OWNER_TRANSFERRED),
                eq(OrgAudit.SESSION), anyLong(), anyString(), eq(NOW));
        verify(store).audit(eq(ORG), eq(ADMIN), eq(OrgAudit.COURSE_TEACHER_ASSIGNED), eq(OrgAudit.COURSE),
                eq(COURSE), anyString(), eq(NOW));
        verify(sessions, never()).cancelIfScheduled(any());
    }

    @Test
    void clearingTheTeacherOrPickingAnUnlinkedOneStartsTheGraceWithoutCancellingOrTransferring() {
        when(store.markTeacherMissing(List.of(COURSE), NOW)).thenReturn(List.of(new CourseRef(COURSE, ORG)));
        when(store.teacherlessScheduledSessions(List.of(COURSE))).thenReturn(List.of(41L));
        when(store.courses(ORG)).thenReturn(List.of(new OrgDtos.Course(COURSE, "수학 A", "수학", null, null, 1,
                LocalTime.of(19, 0), 50, null, null, 30, false, 0)));

        service.updateCourse(ADMIN, ORG, COURSE, courseRequest(null));
        verify(store).markTeacherMissing(List.of(COURSE), NOW);
        verify(sessions).detachScheduledOwner(41L);

        long unlinked = 202L;
        MemberRow unlinkedRow = new MemberRow(unlinked, ORG, null, OrgRole.ORG_TEACHER, null, "미연결",
                OrgMemberStatus.INVITED, NOW, null, NOW);
        when(store.member(ORG, unlinked)).thenReturn(Optional.of(unlinkedRow));
        when(store.lockMember(ORG, unlinked)).thenReturn(Optional.of(unlinkedRow));
        // already waiting: the store keeps the first timestamp and reports nothing newly marked
        when(store.markTeacherMissing(List.of(COURSE), NOW)).thenReturn(List.of());
        service.updateCourse(ADMIN, ORG, COURSE, courseRequest(unlinked));
        verify(store, times(2)).markTeacherMissing(List.of(COURSE), NOW);
        verify(store, times(1)).audit(eq(ORG), eq(ADMIN), eq(OrgAudit.COURSE_TEACHER_MISSING), eq(OrgAudit.COURSE),
                eq(COURSE), anyString(), eq(NOW));
        verify(sessions, never()).cancelIfScheduled(any());
        verify(sessions, never()).transferOrgOwner(any(), any());
        verify(store, never()).clearTeacherMissing(any(), any());
    }

    @Test
    void unchangedTeacherMovesNoRooms() {
        when(store.courses(ORG)).thenReturn(List.of(new OrgDtos.Course(COURSE, "수학 A", "수학", TEACHER_MEMBER,
                "선생님", 1, LocalTime.of(19, 0), 50, null, null, 30, false, 0)));

        service.updateCourse(ADMIN, ORG, COURSE, courseRequest(TEACHER_MEMBER));

        verify(sessions, never()).transferOrgOwner(any(), any());
        verify(store, never()).markTeacherMissing(any(), any());
        verify(store, never()).clearTeacherMissing(any(), any());
    }

    // ---- alerts (PT-146) ----

    @Test
    void alertsListWaitingCoursesWithTheDeletionTimeFromTheGrace() {
        Instant since = NOW.minus(Duration.ofHours(30));
        Instant next = NOW.plus(Duration.ofHours(10));
        when(store.teacherMissingCourses(ORG)).thenReturn(List.of(
                new TeacherMissingRow(COURSE, "수학 A", since, 3, next)));

        List<OrgAlert> alerts = service.alerts(ADMIN, ORG);

        assertThat(alerts).containsExactly(new OrgAlert(OrgAlertType.COURSE_TEACHER_MISSING, COURSE, "수학 A", since,
                since.plus(Duration.ofDays(3)), 3, next));
        assertThat(alerts.getFirst().deleteAt()).isEqualTo(Instant.parse("2026-12-01T18:00:00Z"));
    }

    @Test
    void archivingCancelsRoomsThatHaveNotOpened() {
        when(store.scheduledSessionsOfCourse(COURSE)).thenReturn(List.of(41L));
        when(sessions.cancelIfScheduled(41L)).thenReturn(true);

        service.archiveCourse(ADMIN, ORG, COURSE);

        verify(sessions).cancelIfScheduled(41L);
        verify(store).archiveCourse(COURSE, NOW);
    }

    // ---- occurrences ----

    @Test
    void occurrencePreCreatesARoomOwnedByTheCourseTeacherWithLinkedStudents() {
        Instant start = NOW.plus(Duration.ofDays(1));
        when(sessions.createScheduled(any())).thenReturn(41L);
        when(store.occurrences(COURSE)).thenReturn(List.of(new Occurrence(41L, COURSE, "수학 A", start,
                start.plus(Duration.ofMinutes(50)), SessionStatus.SCHEDULED, 2)));

        Occurrence created = service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(start, null));

        assertThat(created.sessionId()).isEqualTo(41L);
        org.mockito.InOrder lockOrder = org.mockito.Mockito.inOrder(users, store);
        lockOrder.verify(users).lockActiveAccount(TEACHER_USER);
        lockOrder.verify(store).lockCourse(ORG, COURSE);
        verify(sessions).createScheduled(new ScheduledRoom(ORG, COURSE, "수학 A", "수학", TEACHER_USER, 30, start,
                start.plus(Duration.ofMinutes(50)), List.of(STUDENT_USER)));
        verify(store).audit(eq(ORG), eq(ADMIN), eq(OrgAudit.OCCURRENCE_CREATED), eq(OrgAudit.SESSION), eq(41L),
                anyString(), eq(NOW));
    }

    @Test
    void occurrenceRulesPastLengthDuplicateTeacherAndArchive() {
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(NOW, null)),
                HttpStatus.BAD_REQUEST);
        Instant start = NOW.plus(Duration.ofDays(1));
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE,
                new OccurrenceRequest(start, start.plus(Duration.ofHours(13)))), HttpStatus.BAD_REQUEST);
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(start, start)),
                HttpStatus.BAD_REQUEST);
        when(store.occurrenceExists(COURSE, start)).thenReturn(true);
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(start, null)),
                HttpStatus.CONFLICT);

        Instant other = start.plus(Duration.ofDays(1));
        when(store.accountActive(TEACHER_USER)).thenReturn(false);
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(other, null)),
                HttpStatus.CONFLICT);
        when(store.member(ORG, TEACHER_MEMBER)).thenReturn(Optional.of(teacher(OrgMemberStatus.INVITED)));
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(other, null)),
                HttpStatus.CONFLICT);
        when(store.lockCourse(ORG, COURSE)).thenReturn(Optional.of(course(false, null)));
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(other, null)),
                HttpStatus.CONFLICT);
        when(store.lockCourse(ORG, COURSE)).thenReturn(Optional.of(course(true, TEACHER_MEMBER)));
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(other, null)),
                HttpStatus.CONFLICT);
        when(store.lockCourse(ORG, COURSE)).thenReturn(Optional.empty());
        assertStatus(() -> service.createOccurrence(ADMIN, ORG, COURSE, new OccurrenceRequest(other, null)),
                HttpStatus.NOT_FOUND);
        verify(sessions, never()).createScheduled(any());
    }

    @Test
    void generateUsesTheWeeklyScheduleInTheOrgTimeZoneAndSkipsExistingStarts() {
        // Mondays 19:00 KST = 10:00Z; today (Mon 09:00 KST) is included, the period ends 2026-12-14
        Instant first = Instant.parse("2026-11-30T10:00:00Z");
        Instant second = Instant.parse("2026-12-07T10:00:00Z");
        Instant third = Instant.parse("2026-12-14T10:00:00Z");
        when(store.occurrenceExists(COURSE, second)).thenReturn(true);
        when(sessions.createScheduled(any())).thenReturn(41L, 43L);
        when(store.occurrences(COURSE)).thenReturn(List.of(
                new Occurrence(41L, COURSE, "수학 A", first, first.plusSeconds(3000), SessionStatus.SCHEDULED, 2),
                new Occurrence(43L, COURSE, "수학 A", third, third.plusSeconds(3000), SessionStatus.SCHEDULED, 2)));

        List<Occurrence> created = service.generateOccurrences(ADMIN, ORG, COURSE, new GenerateRequest(null, null));

        assertThat(created).extracting(Occurrence::scheduledAt).containsExactly(first, third);
        ArgumentCaptor<ScheduledRoom> rooms = ArgumentCaptor.forClass(ScheduledRoom.class);
        verify(sessions, times(2)).createScheduled(rooms.capture());
        assertThat(rooms.getAllValues()).extracting(ScheduledRoom::scheduledAt).containsExactly(first, third);
        assertThat(rooms.getAllValues()).extracting(ScheduledRoom::scheduledEndAt)
                .containsExactly(first.plus(Duration.ofMinutes(50)), third.plus(Duration.ofMinutes(50)));
    }

    @Test
    void cancelOnlyLiveOccurrencesOfThatCourse() {
        when(store.courseSession(ORG, COURSE, 41L)).thenReturn(Optional.of(new SessionRef(41L, COURSE,
                SessionStatus.SCHEDULED, false)));
        when(sessions.cancelScheduled(41L)).thenReturn(true);
        service.cancelOccurrence(ADMIN, ORG, COURSE, 41L);
        verify(store).audit(ORG, ADMIN, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, 41L, null, NOW);

        when(store.courseSession(ORG, COURSE, 42L)).thenReturn(Optional.of(new SessionRef(42L, COURSE,
                SessionStatus.ENDED, true)));
        assertStatus(() -> service.cancelOccurrence(ADMIN, ORG, COURSE, 42L), HttpStatus.CONFLICT);
        when(store.courseSession(ORG, COURSE, 43L)).thenReturn(Optional.empty());
        assertStatus(() -> service.cancelOccurrence(ADMIN, ORG, COURSE, 43L), HttpStatus.NOT_FOUND);
        verify(sessions, never()).cancelScheduled(42L);
    }

    private static CourseRequest courseRequest(Long teacherMemberId) {
        return new CourseRequest("수학 A", "수학", teacherMemberId, 1, LocalTime.of(19, 0), 50, null, null, 30);
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call)
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(status));
    }
}
