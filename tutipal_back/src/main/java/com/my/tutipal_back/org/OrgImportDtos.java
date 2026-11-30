package com.my.tutipal_back.org;

import java.time.Instant;
import java.util.List;

/** PT-136 기관 CSV 가져오기 API 요청 · 응답 (/api/orgs/{orgId}/admin/imports). */
public final class OrgImportDtos {

    private OrgImportDtos() {
    }

    public enum ImportKind {
        MEMBERS, COURSES
    }

    /** EXPIRED 는 저장하지 않고 읽을 때 계산한다 (PREVIEW 인데 expiresAt 이 지남). */
    public enum ImportStatus {
        PREVIEW, COMMITTED, EXPIRED
    }

    public enum ImportAction {
        CREATE, UPDATE, SKIP_UNCHANGED, ERROR
    }

    public record ImportCounts(int create, int update, int skipUnchanged, int error) {
    }

    /** rowNumber = 파일 줄 번호 (머리글 = 1). label = 이름(MEMBERS) 또는 강좌 이름(COURSES). message = 오류 · 바뀌는 내용. */
    public record ImportRow(int rowNumber, String externalId, String label, ImportAction action, String message) {
    }

    public record ImportBatchSummary(long id, ImportKind kind, ImportStatus status, String fileName,
                                     Instant createdAt, Instant expiresAt, Instant committedAt, int totalRows,
                                     ImportCounts counts) {
    }

    /** committable = PREVIEW(만료 전) 이고 오류 줄이 없음. */
    public record ImportBatch(long id, ImportKind kind, ImportStatus status, String fileName, Instant createdAt,
                              Instant expiresAt, Instant committedAt, int totalRows, ImportCounts counts,
                              boolean committable, List<ImportRow> rows) {
    }

    /** 새로 초대한 사람의 연결 코드. 이 응답에서 한 번만 보인다 (서버에는 해시만). */
    public record IssuedCode(long memberId, String externalId, String displayName, OrgRole orgRole,
                             String claimCode, Instant expiresAt) {
    }

    /**
     * 강좌 한 줄의 반영 결과. occurrencesCreated = 이번에 만든 회차 수. note = 회차를 만들지 못한 이유 등 (없으면 null).
     */
    public record CourseResult(int rowNumber, String externalId, long courseId, ImportAction action,
                               int studentsAdded, int occurrencesCreated, String note) {
    }

    /**
     * claimCodes · claimCodesCsv 는 MEMBERS 에서 새로 초대한 사람이 있을 때만 (없으면 빈 목록 · null). claimCodesCsv 는
     * UTF-8 BOM 으로 시작하는 CSV 글 (external_id,display_name,role,claim_code,expires_at), 수식 주입 방지 처리됨.
     */
    public record CommitResult(ImportBatch batch, List<IssuedCode> claimCodes, String claimCodesCsv,
                               List<CourseResult> courses) {
    }
}
