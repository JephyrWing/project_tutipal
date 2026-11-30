package com.my.tutipal_back.attendance;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.attendance.AttendanceStore.OccurrenceRow;
import com.my.tutipal_back.attendance.AttendanceStore.OrgStudent;
import com.my.tutipal_back.attendance.AttendanceStore.Row;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.AttendanceCounts;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.CourseAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceSummary;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OrgAttendee;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgAccess;
import com.my.tutipal_back.org.OrgRole;
import com.my.tutipal_back.users.entity.User;

/**
 * PT-147 attendance of an org's course occurrences for the institution admin (ORG_ADMIN of that org; others 403,
 * a course of another org or an occurrence of another course 404). ORG_ADMIN is never a room owner, so this does not
 * go through the session-teacher check; it reads the same roster as the teacher API (AttendanceStore#rosters) and the
 * same LATE / dwell rules (AttendancePolicy). Attendance only: no learning data, no live presence. Reads are not
 * audited. Past retention: one occurrence 410 (like the teacher API), the overview marks it expired.
 */
@Service
@Transactional(readOnly = true)
class OrgAttendanceService {

    static final int MAX_OCCURRENCES = 100;
    static final int MAX_PERIOD_DAYS = 366;
    static final int DEFAULT_PERIOD_DAYS = 30;
    private static final String UNKNOWN_NAME = "(알 수 없음)";

    private final AttendanceStore store;
    private final AttendancePolicy policy;
    private final OrgAccess access;

    OrgAttendanceService(AttendanceStore store, AttendancePolicy policy, OrgAccess access) {
        this.store = store;
        this.policy = policy;
        this.access = access;
    }

    OccurrenceAttendance occurrence(long actorId, long orgId, long courseId, long sessionId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        requireCourse(orgId, courseId);
        OccurrenceRow o = store.orgOccurrence(orgId, courseId, sessionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "회차를 찾을 수 없어요"));
        if (policy.expired(o.endedAt())) {
            throw new ApiException(HttpStatus.GONE, "출석 기록 보관 기간이 지났어요");
        }
        List<OrgAttendee> students = List.of();
        AttendanceCounts counts = AttendanceCounts.NONE;
        boolean held = held(o);
        if (held) {
            List<Row> rows = store.roster(sessionId);
            Map<Long, OrgStudent> people = store.orgStudents(orgId, rows.stream().map(Row::userId).toList());
            students = rows.stream().map(r -> attendee(o, r, people.get(r.userId()))).toList();
            counts = count(o, rows);
        }
        return new OccurrenceAttendance(o.sessionId(), o.courseId(), o.status(), o.scheduledAt(), o.scheduledEndAt(),
                o.startedAt(), o.endedAt(), held, policy.lateAfter().toMinutes(), counts, students);
    }

    /**
     * Occurrences starting in [from, to] (dates in the org's time zone, both inclusive). Defaults: to = today,
     * from = to - 29 days. from after to, or a period longer than 366 days → 400. At most 100, earliest first.
     */
    CourseAttendance course(long actorId, long orgId, long courseId, LocalDate from, LocalDate to) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        requireCourse(orgId, courseId);
        String timeZone = store.orgTimeZone(orgId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "기관을 찾을 수 없어요"));
        ZoneId zone = ZoneId.of(timeZone);
        LocalDate end = to != null ? to : (from != null ? from.plusDays(DEFAULT_PERIOD_DAYS - 1)
                : LocalDate.ofInstant(policy.now(), zone));
        LocalDate begin = from != null ? from : end.minusDays(DEFAULT_PERIOD_DAYS - 1);
        if (begin.isAfter(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "시작일이 종료일보다 늦어요");
        }
        if (ChronoUnit.DAYS.between(begin, end) + 1 > MAX_PERIOD_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "기간은 " + MAX_PERIOD_DAYS + "일까지 조회할 수 있어요");
        }
        List<OccurrenceRow> found = store.orgOccurrences(orgId, courseId, begin.atStartOfDay(zone).toInstant(),
                end.plusDays(1).atStartOfDay(zone).toInstant(), MAX_OCCURRENCES + 1);
        boolean truncated = found.size() > MAX_OCCURRENCES;
        List<OccurrenceRow> page = truncated ? found.subList(0, MAX_OCCURRENCES) : found;

        List<Long> countable = new ArrayList<>();
        for (OccurrenceRow o : page) {
            if (held(o) && !policy.expired(o.endedAt())) {
                countable.add(o.sessionId());
            }
        }
        Map<Long, List<Row>> rosters = store.rosters(countable);
        List<OccurrenceSummary> items = page.stream().map(o -> {
            boolean expired = policy.expired(o.endedAt());
            boolean held = held(o);
            AttendanceCounts counts = expired ? null
                    : held ? count(o, rosters.getOrDefault(o.sessionId(), List.of())) : AttendanceCounts.NONE;
            return new OccurrenceSummary(o.sessionId(), o.status(), o.scheduledAt(), o.scheduledEndAt(),
                    o.startedAt(), o.endedAt(), held, expired, counts, counts == null || !held ? null : counts.rate());
        }).toList();
        return new CourseAttendance(courseId, begin, end, timeZone, policy.lateAfter().toMinutes(), items,
                truncated);
    }

    /**
     * Took place (or is taking place): OPEN, or ENDED / CANCELLED with at least one student join. SCHEDULED is not
     * held. An ENDED or CANCELLED occurrence nobody ever joined is not held either: there is no "opened at" record,
     * and the scheduler can end a SCHEDULED room directly (server down through the whole slot) or an admin can cancel
     * an open one, so "nobody came" cannot be told from "never opened"; nobody is marked absent then.
     */
    private static boolean held(OccurrenceRow o) {
        return switch (o.status()) {
            case SCHEDULED -> false;
            case OPEN -> true;
            case ENDED, CANCELLED -> o.attended();
        };
    }

    private AttendanceCounts count(OccurrenceRow o, List<Row> rows) {
        long present = 0;
        long late = 0;
        long absent = 0;
        for (Row r : rows) {
            switch (policy.status(o.startedAt(), r.firstJoinedAt())) {
                case PRESENT -> present++;
                case LATE -> late++;
                case ABSENT -> absent++;
            }
        }
        return new AttendanceCounts(present, late, absent, rows.size());
    }

    private OrgAttendee attendee(OccurrenceRow o, Row r, OrgStudent person) {
        Long memberId = null;
        String name = UNKNOWN_NAME;
        if (person != null && person.withdrawn()) {
            name = User.WITHDRAWN_NAME;
        } else if (person != null) {
            memberId = person.memberId();
            name = person.displayName() != null ? person.displayName()
                    : person.accountName() != null ? person.accountName() : UNKNOWN_NAME;
        }
        return new OrgAttendee(r.userId(), memberId, name, policy.status(o.startedAt(), r.firstJoinedAt()),
                r.firstJoinedAt(),
                AttendancePolicy.minutes(policy.dwellSeconds(r.dwellSeconds(), r.openSince(), o.endedAt())),
                r.participant());
    }

    private void requireCourse(long orgId, long courseId) {
        if (!store.courseInOrg(orgId, courseId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "강좌를 찾을 수 없어요");
        }
    }
}
