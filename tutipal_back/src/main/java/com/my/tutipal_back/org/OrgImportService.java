package com.my.tutipal_back.org;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.GenerateRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgImportDtos.CommitResult;
import com.my.tutipal_back.org.OrgImportDtos.CourseResult;
import com.my.tutipal_back.org.OrgImportDtos.ImportAction;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatch;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatchSummary;
import com.my.tutipal_back.org.OrgImportDtos.ImportCounts;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.org.OrgImportDtos.ImportRow;
import com.my.tutipal_back.org.OrgImportDtos.ImportStatus;
import com.my.tutipal_back.org.OrgImportDtos.IssuedCode;
import com.my.tutipal_back.org.OrgImportPlanner.CourseChange;
import com.my.tutipal_back.org.OrgImportPlanner.Planned;
import com.my.tutipal_back.org.OrgImportPlanner.SourceRow;
import com.my.tutipal_back.org.OrgImportStore.BatchRow;
import com.my.tutipal_back.org.OrgImportStore.StoredRow;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-136 기관 명단 · 강좌 CSV 가져오기. 올리기 = 미리보기만 저장 (명단 · 강좌는 그대로), 반영(commit) = 한 트랜잭션에서
 * 오류 줄이 없을 때 한 번만. 반영할 때 저장해 둔 줄을 지금 DB 와 다시 비교하므로 미리보기 뒤에 바뀐 것은 409 로 막는다.
 * 명단 · 강좌 쓰기는 모두 {@link OrgRosterService} 의 공개 메서드(권한 확인 · 잠금 · 감사 기록 포함)를 거친다.
 * 같은 파일을 다시 올리면 번호(external_id)로 맞춰 SKIP_UNCHANGED / UPDATE 가 되고 중복은 생기지 않는다.
 * 새로 초대한 사람의 연결 코드는 반영 응답에서 한 번만 돌려주고 저장하지 않는다.
 */
@Service
@Transactional(readOnly = true)
public class OrgImportService {

    private static final int RECENT_BATCHES = 20;
    private static final int FILE_NAME_MAX = 200;
    private static final List<String> CLAIM_CSV_COLUMNS =
            List.of("external_id", "display_name", "role", "claim_code", "expires_at");

    private final OrgRosterService roster;
    private final OrgStore store;
    private final OrgImportStore importStore;
    private final OrgAccess access;
    private final UserService users;
    private final OrgImportProperties properties;
    private final OrgImportPlanner planner;
    private final Clock clock;

    @Autowired
    public OrgImportService(OrgRosterService roster, OrgStore store, OrgImportStore importStore, OrgAccess access,
                            UserService users, OrgImportProperties properties, OrgProperties orgProperties) {
        this(roster, store, importStore, access, users, properties, orgProperties, Clock.systemUTC());
    }

    OrgImportService(OrgRosterService roster, OrgStore store, OrgImportStore importStore, OrgAccess access,
                     UserService users, OrgImportProperties properties, OrgProperties orgProperties, Clock clock) {
        this.roster = roster;
        this.store = store;
        this.importStore = importStore;
        this.access = access;
        this.users = users;
        this.properties = properties;
        this.planner = new OrgImportPlanner(store, importStore, properties, orgProperties, clock);
        this.clock = clock;
    }

    /** CSV 를 읽어 미리보기(각 줄의 CREATE / UPDATE / SKIP_UNCHANGED / ERROR)를 저장한다. 명단 · 강좌는 바꾸지 않는다. */
    @Transactional
    public ImportBatch upload(long actorId, long orgId, ImportKind kind, MultipartFile file) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        if (kind == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "가져올 종류(kind)를 MEMBERS 또는 COURSES 로 정해 주세요");
        }
        if (file == null || file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CSV 파일을 골라 주세요");
        }
        long max = properties.maxFileSize().toBytes();
        if (file.getSize() > max) {
            throw tooLarge();
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "파일을 읽지 못했어요. 다시 올려 주세요");
        }
        if (bytes.length > max) {
            throw tooLarge();
        }
        List<SourceRow> rows = OrgImportPlanner.read(kind, bytes, properties.maxRows());
        List<Planned> planned = planner.plan(orgId, kind, rows);
        ImportCounts counts = counts(planned);
        Instant now = clock.instant();
        long batchId = importStore.insertBatch(orgId, kind, fileName(file.getOriginalFilename()), planned.size(),
                counts, actorId, now, now.plus(properties.batchTtl()));
        importStore.insertRows(batchId, planned.stream().map(p -> new StoredRow(p.rowNumber(), p.externalId(),
                p.label(), p.action(), p.message(), OrgCsv.formatRow(p.cells(), false), p.baseState())).toList());
        return batch(orgId, batchId);
    }

    public ImportBatch get(long actorId, long orgId, long batchId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        return batch(orgId, batchId);
    }

    /** 최근 가져오기 (만료되면 정리 작업이 지운다). */
    public List<ImportBatchSummary> recent(long actorId, long orgId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        Instant now = clock.instant();
        return importStore.recentBatches(orgId, RECENT_BATCHES).stream()
                .map(b -> new ImportBatchSummary(b.id(), b.kind(), status(b, now), b.fileName(), b.createdAt(),
                        b.expiresAt(), b.committedAt(), b.totalRows(), b.counts()))
                .toList();
    }

    /**
     * 미리보기를 반영한다 (한 트랜잭션, 한 번만). 이미 반영 · 만료 · 오류 줄 있음 · 미리보기 뒤 명단이 바뀌어 지금 보면 오류인 줄이
     * 있음 → 409 (아무것도 바뀌지 않음).
     */
    @Transactional
    public CommitResult commit(long actorId, long orgId, long batchId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        BatchRow batch = importStore.lockBatch(orgId, batchId).orElseThrow(OrgImportService::batchNotFound);
        Instant now = clock.instant();
        if (batch.committed()) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 반영한 가져오기예요");
        }
        if (!now.isBefore(batch.expiresAt())) {
            throw new ApiException(HttpStatus.CONFLICT, "미리보기 유효 시간이 지났어요. 파일을 다시 올려 주세요");
        }
        if (batch.counts().error() > 0) {
            throw new ApiException(HttpStatus.CONFLICT,
                    "오류가 있는 줄 " + batch.counts().error() + "개를 고친 뒤 파일을 다시 올려 주세요");
        }
        List<StoredRow> previewRows = importStore.rows(batchId);
        List<SourceRow> sources = previewRows.stream()
                .map(r -> new SourceRow(r.rowNumber(), OrgCsv.parseRow(r.cells()), null)).toList();
        lockReferencedRows(orgId, batch.kind(), sources);
        List<Planned> planned = planner.plan(orgId, batch.kind(), sources);
        // 관리자가 본 미리보기와 다른 변경은 하지 않는다: 다시 분류한 결과(종류 · 바뀌는 내용)나 분류할 때 본 DB 상태가
        // 하나라도 다르면 409 (예: 미리보기 뒤 다른 관리자가 같은 강좌 이름을 고침)
        for (int i = 0; i < planned.size(); i++) {
            Planned p = planned.get(i);
            StoredRow seen = previewRows.get(i);
            if (p.action() != seen.action() || !Objects.equals(p.message(), seen.message())
                    || !Objects.equals(p.baseState(), seen.baseState())) {
                String reason = p.action() == ImportAction.ERROR ? p.message() : "미리보기와 달라짐";
                throw new ApiException(HttpStatus.CONFLICT, OrgImportPlanner.clip("미리보기 뒤에 명단이나 강좌가 "
                        + "바뀌었어요. 파일을 다시 올려 주세요 (" + p.rowNumber() + "행: " + reason + ")", 300));
            }
        }

        List<IssuedCode> codes = new ArrayList<>();
        List<CourseResult> courses = new ArrayList<>();
        for (Planned p : planned) {
            if (batch.kind() == ImportKind.MEMBERS) {
                applyMember(actorId, orgId, batchId, p, codes, now);
            } else {
                courses.add(applyCourse(actorId, orgId, p));
            }
        }
        ImportCounts counts = counts(planned);
        boolean marked = importStore.markCommitted(batchId, planned.stream().map(p -> new StoredRow(p.rowNumber(),
                p.externalId(), p.label(), p.action(), p.message(), null, null)).toList(), counts, actorId, now,
                now.plus(properties.batchTtl()));
        if (!marked) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 반영한 가져오기예요");
        }
        store.audit(orgId, actorId, OrgAudit.IMPORT_COMMITTED, OrgAudit.ORG, orgId,
                "batch=" + batchId + "; kind=" + batch.kind() + "; create=" + counts.create() + "; update="
                        + counts.update() + "; skip=" + counts.skipUnchanged(), now);
        return new CommitResult(batch(orgId, batchId), List.copyOf(codes), codes.isEmpty() ? null : claimCsv(codes),
                List.copyOf(courses));
    }

    /** 빈 양식: UTF-8 BOM + 머리글 한 줄. */
    public String template(long actorId, long orgId, ImportKind kind) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        return "\uFEFF" + OrgCsv.formatRow(OrgImportPlanner.columns(kind), false) + "\r\n";
    }

    // ---- 반영 ----

    /**
     * 다시 분류하기 전에 이 파일이 가리키는 기존 명단 행 · 강좌 행을 잠근다 (명단 → 강좌 순, OrgRosterService 와 같은 순서).
     * 그래서 지문 비교와 쓰기 사이에 다른 관리자가 같은 행을 고쳐 덮어쓰이는 일이 없다 (그 요청은 이 반영이 끝날 때까지 기다림).
     * 순서: 번호별 advisory 잠금(해시 순) → 명단 행 → 강좌 행. 혹시 다른 경로와 겹쳐 유일 제약에 걸리면 전역 처리기가 409 로
     * 바꾸고 트랜잭션 전체가 되돌려진다.
     */
    private void lockReferencedRows(long orgId, ImportKind kind, List<SourceRow> sources) {
        Set<String> memberIds = new TreeSet<>();
        Set<String> courseIds = new TreeSet<>();
        for (SourceRow row : sources) {
            List<String> c = row.cells();
            if (kind == ImportKind.MEMBERS) {
                memberIds.add(c.get(0));
            } else {
                courseIds.add(c.get(0));
                memberIds.add(c.get(3));
                memberIds.addAll(OrgImportPlanner.studentIds(c.get(4)));
            }
        }
        memberIds.remove("");
        courseIds.remove("");
        // 아직 없는 번호는 잠글 행이 없다: 같은 기관 · 같은 번호를 만드는 다른 반영과 줄을 세우려고 번호마다 트랜잭션 advisory
        // 잠금을 먼저 잡는다. 뒤에 온 반영은 앞 반영이 끝난 뒤 다시 분류하므로 CREATE 가 아니게 되어 409 (중복 키 오류 대신).
        Set<String> keys = new TreeSet<>();
        for (String id : memberIds) {
            keys.add("org-import:" + orgId + ":member:" + id);
        }
        for (String id : courseIds) {
            keys.add("org-import:" + orgId + ":course:" + id);
        }
        importStore.lockImportKeys(keys);
        importStore.lockMembersByExternalId(orgId, memberIds);
        importStore.lockCoursesByExternalId(orgId, courseIds);
    }

    private void applyMember(long actorId, long orgId, long batchId, Planned p, List<IssuedCode> codes,
                             Instant now) {
        switch (p.action()) {
            case CREATE -> {
                IssuedMember issued = roster.inviteMember(actorId, orgId, p.member().invite());
                codes.add(new IssuedCode(issued.member().id(), issued.member().externalId(),
                        issued.member().displayName(), issued.member().orgRole(), issued.claimCode().code(),
                        issued.claimCode().expiresAt()));
            }
            case UPDATE -> {
                MemberRow member = store.lockMember(orgId, p.member().memberId())
                        .filter(m -> m.status() != OrgMemberStatus.REMOVED)
                        .orElseThrow(OrgImportService::changedMeanwhile);
                importStore.updateMemberName(member.id(), p.member().newName(), now);
                store.audit(orgId, actorId, OrgAudit.MEMBER_UPDATED, OrgAudit.MEMBER, member.id(),
                        "import batch=" + batchId, now);
            }
            default -> {
                // SKIP_UNCHANGED: nothing to write
            }
        }
    }

    private CourseResult applyCourse(long actorId, long orgId, Planned p) {
        CourseChange change = p.course();
        long courseId;
        if (p.action() == ImportAction.CREATE) {
            Course course = roster.createCourse(actorId, orgId, change.request());
            importStore.setCourseExternalId(course.id(), change.externalId());
            courseId = course.id();
        } else {
            courseId = change.courseId();
            if (change.fieldsChanged()) {
                roster.updateCourse(actorId, orgId, courseId, change.request());
            }
        }
        for (Long memberId : change.addStudents()) {
            roster.addCourseMember(actorId, orgId, courseId, memberId);
        }
        int occurrences = 0;
        String note = occurrenceBlocker(orgId, change.request());
        if (note == null) {
            occurrences = roster.generateOccurrences(actorId, orgId, courseId, new GenerateRequest(null, null)).size();
        }
        return new CourseResult(p.rowNumber(), change.externalId(), courseId, p.action(), change.addStudents().size(),
                occurrences, note);
    }

    /** 회차를 만들 수 없는 이유 (generateOccurrences 가 409 · 400 으로 전체 반영을 되돌리지 않게 먼저 본다). null = 만들 수 있음. */
    private String occurrenceBlocker(long orgId, CourseRequest request) {
        if (request.weekday() == null || request.startTime() == null) {
            return "요일 · 시작 시각이 없어 회차를 만들지 않았어요";
        }
        if (request.periodEnd() == null) {
            return "끝 날짜(period_end)가 없어 회차를 만들지 않았어요";
        }
        if (request.teacherMemberId() == null) {
            return "담당 선생님이 없어 회차를 만들지 않았어요";
        }
        MemberRow teacher = store.member(orgId, request.teacherMemberId()).orElse(null);
        if (teacher == null || teacher.status() != OrgMemberStatus.ACTIVE || teacher.userId() == null
                || !store.accountActive(teacher.userId())) {
            return "담당 선생님이 계정을 연결한 뒤 강좌 화면에서 회차를 만들 수 있어요";
        }
        return null;
    }

    // ---- 보기 ----

    private ImportBatch batch(long orgId, long batchId) {
        BatchRow b = importStore.batch(orgId, batchId).orElseThrow(OrgImportService::batchNotFound);
        ImportStatus status = status(b, clock.instant());
        List<ImportRow> rows = importStore.rows(batchId).stream()
                .map(r -> new ImportRow(r.rowNumber(), r.externalId(), r.label(), r.action(), r.message())).toList();
        return new ImportBatch(b.id(), b.kind(), status, b.fileName(), b.createdAt(), b.expiresAt(), b.committedAt(),
                b.totalRows(), b.counts(), status == ImportStatus.PREVIEW && b.counts().error() == 0, rows);
    }

    private static ImportStatus status(BatchRow b, Instant now) {
        if (b.committed()) {
            return ImportStatus.COMMITTED;
        }
        return now.isBefore(b.expiresAt()) ? ImportStatus.PREVIEW : ImportStatus.EXPIRED;
    }

    private static ImportCounts counts(List<Planned> planned) {
        int create = 0;
        int update = 0;
        int skip = 0;
        int error = 0;
        for (Planned p : planned) {
            switch (p.action()) {
                case CREATE -> create++;
                case UPDATE -> update++;
                case SKIP_UNCHANGED -> skip++;
                case ERROR -> error++;
            }
        }
        return new ImportCounts(create, update, skip, error);
    }

    /** 연결 코드 CSV (UTF-8 BOM, CRLF). 이름 · 번호는 사람이 적은 값이라 수식 주입을 막는다. */
    static String claimCsv(List<IssuedCode> codes) {
        StringBuilder sb = new StringBuilder("\uFEFF").append(OrgCsv.formatRow(CLAIM_CSV_COLUMNS, true))
                .append("\r\n");
        for (IssuedCode code : codes) {
            sb.append(OrgCsv.formatRow(List.of(nullToEmpty(code.externalId()), code.displayName(),
                    code.orgRole() == OrgRole.ORG_TEACHER ? "TEACHER" : "STUDENT", code.claimCode(),
                    code.expiresAt().toString()), true)).append("\r\n");
        }
        return sb.toString();
    }

    private static String fileName(String original) {
        if (original == null) {
            return null;
        }
        String name = original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).codePoints()
                .filter(cp -> !Character.isISOControl(cp))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().strip();
        return name.isEmpty() ? null : OrgImportPlanner.clip(name, FILE_NAME_MAX);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private ApiException tooLarge() {
        return new ApiException(HttpStatus.CONTENT_TOO_LARGE,
                "CSV 파일은 " + properties.maxFileSize().toKilobytes() + "KB 까지 올릴 수 있어요");
    }

    private static ApiException batchNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "가져오기를 찾을 수 없어요. 파일을 다시 올려 주세요");
    }

    private static ApiException changedMeanwhile() {
        return new ApiException(HttpStatus.CONFLICT, "미리보기 뒤에 명단이 바뀌었어요. 파일을 다시 올려 주세요");
    }
}
